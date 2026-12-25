package com.labs64.netlicensing.gateway.ops;

import static com.labs64.netlicensing.gateway.support.SafeLog.printable;

import java.io.PrintStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.IntStream;

import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.inbox.EventReport;
import com.labs64.netlicensing.gateway.inbox.Inbox;
import com.labs64.netlicensing.gateway.ledger.Grant;
import com.labs64.netlicensing.gateway.ledger.GrantReport;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.out.DeliveryReport;
import com.labs64.netlicensing.gateway.out.Outbox;
import com.labs64.netlicensing.gateway.out.TargetReport;
import com.labs64.netlicensing.gateway.support.Counts;

/**
 * What an operator can ask and do while the Gateway runs. Ids and numbers are looked up as they are and shown masked;
 * nothing else that an event holds is shown.
 */
@Component
public class Commands {

    private static final int OK = 0;
    /** Nothing was found or done. */
    private static final int NOTHING = 1;
    private static final int NEEDS_ATTENTION = 3;
    private static final int LONGEST_LIST = 100;
    private static final String FAILED = "--failed";
    /** What an address is shown as. */
    private static final String MASKED = printable("@");
    private static final String USAGE = """
            status             how much waits, has failed and is done, and what needs attention
            events [--failed]  the latest events
            explain <number>   why a license exists or does not: a purchase or license number
            targets            the systems that hear about changes
            retry <id>         apply a failed event or send a failed delivery again
            retry --failed     the same for all of them
            dismiss <id>       stop reporting a failed event, a failed delivery or another problem
            An id or number can be narrowed to one source: <source>/<id>
            """;

    private final Inbox inbox;
    private final Ledger ledger;
    private final Outbox outbox;

    public Commands(final Inbox inbox, final Ledger ledger, final Outbox outbox) {
        this.inbox = inbox;
        this.ledger = ledger;
        this.outbox = outbox;
    }

    /** @return the exit code */
    public int run(final List<String> args, final PrintStream out) {
        final String name = args.isEmpty() ? "" : args.getFirst();
        if (args.size() == 1) {
            return switch (name) {
                case "status" -> status(out);
                case "events" -> events(false, out);
                case "targets" -> targets(out);
                default -> usage(out);
            };
        }
        if (args.size() != 2) {
            return usage(out);
        }
        final String id = args.get(1);
        if (FAILED.equals(id)) {
            return switch (name) {
                case "events" -> events(true, out);
                case "retry" -> retryAll(out);
                default -> usage(out);
            };
        }
        if (id.isBlank() || id.startsWith("--")) {
            return usage(out);
        }
        if (id.contains(MASKED)) {
            out.println(MASKED + " stands for a value that may be an e-mail address. Use the real one.");
            return NOTHING;
        }
        return switch (name) {
            case "explain" -> explain(id, out);
            case "retry" -> retry(id, out);
            case "dismiss" -> dismiss(id, out);
            default -> usage(out);
        };
    }

    private static int usage(final PrintStream out) {
        out.print(USAGE);
        return NOTHING;
    }

    // what there is

    private int status(final PrintStream out) {
        out.printf("%-11s%8s%8s%8s  %s%n", "", "waiting", "failed", "done", "oldest waiting");
        count(out, "events", inbox.counts(),
                inbox.oldestWaiting().map(event -> time(event.received()) + " " + name(event)));
        count(out, "purchases", ledger.counts(), ledger.oldestDue().map(purchase -> purchase.events().stream()
                .findFirst().flatMap(inbox::find).map(event -> time(event.received()) + " ").orElse("")
                + name(purchase.source(), purchase.number())));
        count(out, "deliveries", outbox.reports().stream().map(TargetReport::deliveries)
                .reduce(new Counts(0, 0, 0), Counts::plus),
                outbox.oldestWaiting().map(delivery -> time(delivery.at()) + " " + printable(delivery.id())));
        out.println();
        final List<Problem> problems = ledger.problems();
        if (problems.isEmpty()) {
            out.println("Nothing needs attention.");
            return OK;
        }
        out.println("Needs attention: " + problems.size());
        list(out, problems.reversed().stream().limit(LONGEST_LIST).map(problem -> "  " + describe(problem)).toList(),
                problems.size());
        return NEEDS_ATTENTION;
    }

    private static void count(final PrintStream out, final String what, final Counts counts,
            final Optional<String> oldest) {
        out.printf("%-11s%8d%8d%8d  %s%n", what, counts.waiting(), counts.failed(), counts.done(),
                oldest.orElse("-"));
    }

    private int events(final boolean onlyFailed, final PrintStream out) {
        final Counts counts = inbox.counts();
        list(out, inbox.latest(onlyFailed, LONGEST_LIST).stream().map(Commands::describe).toList(),
                onlyFailed ? counts.failed() : counts.waiting() + counts.failed() + counts.done());
        return OK;
    }

    private int targets(final PrintStream out) {
        final List<TargetReport> targets = outbox.reports();
        if (!targets.isEmpty()) {
            out.printf("%-20s%8s%8s  %s%n", "", "waiting", "failed", "last success");
        }
        list(out, targets.stream().limit(LONGEST_LIST).map(target -> String.format("%-20s%8d%8d  %s%s",
                printable(target.name()), target.deliveries().waiting(), target.deliveries().failed(),
                target.lastSuccess() == null ? "none on record" : time(target.lastSuccess()),
                target.enabled() ? "" : " (not switched on)")).toList(), targets.size());
        return OK;
    }

    private int explain(final String number, final PrintStream out) {
        final List<GrantReport> purchases = lookUp(number, ledger::find, GrantReport::source);
        if (purchases.isEmpty()) {
            return unknown(number, out);
        }
        for (final GrantReport purchase : purchases) {
            explain(purchase, out);
        }
        return OK;
    }

    private void explain(final GrantReport purchase, final PrintStream out) {
        final Grant grant = purchase.grant();
        out.println(name(purchase.source(), purchase.number()));
        if (grant == null) {
            out.println("  no purchase has arrived, only refunds");
        } else {
            out.println("  customer " + orNone(grant.customer()) + ", product " + orNone(grant.product())
                    + (grant.template() == null ? ", taken over from NetLicensing, the purchase has not arrived"
                            : ", template " + printable(grant.template())));
            out.println("  " + grant.bought() + " bought, " + purchase.owed() + " owed");
            out.println("  " + sync(purchase.sync(), grant.attempts()));
        }
        ledger.problemsAbout(purchase.number()).stream()
                .filter(problem -> purchase.source().equals(problem.source()))
                .forEach(problem -> out.println("  needs attention: " + describe(problem)));

        section(out, "events", purchase.events().stream().limit(LONGEST_LIST).map(inbox::find)
                .flatMap(Optional::stream).map(Commands::describe).toList(), purchase.events().size());
        if (grant == null) {
            return;
        }
        final List<Integer> units = new ArrayList<>(purchase.units().keySet()).reversed();
        section(out, "licenses", units.stream().limit(LONGEST_LIST)
                .map(n -> printable(grant.license(n)) + " " + state(purchase.units().get(n).name())).toList(),
                units.size());
        final List<DeliveryReport> deliveries = outbox.find(purchase.source(),
                IntStream.rangeClosed(1, grant.bought()).mapToObj(grant::license).distinct().toList());
        section(out, "deliveries", deliveries.stream().limit(LONGEST_LIST).map(Commands::describe).toList(),
                deliveries.size());
    }

    private static String sync(final GrantReport.Sync sync, final int attempts) {
        if (!sync.due()) {
            return "in line with NetLicensing";
        }
        if (sync.lastError() == null) {
            return "waits for its sync with NetLicensing";
        }
        return "sync failed " + many(attempts, "time", "times") + ", last with " + printable(sync.lastError())
                + ", next try " + (sync.next() == null ? "now" : time(sync.next()));
    }

    // what can be done

    private int retryAll(final PrintStream out) {
        final int events = inbox.retryAll();
        final int deliveries = outbox.retryAll();
        final int left = outbox.reports().stream().filter(target -> !target.enabled())
                .mapToInt(target -> target.deliveries().failed()).sum();
        if (events > 0) {
            out.println(many(events, "event", "events") + " will be applied again");
        }
        if (deliveries > 0) {
            out.println(many(deliveries, "delivery", "deliveries") + " will be sent again");
        }
        if (left > 0) {
            out.println(left == 1 ? "1 failed delivery belongs to a target that is not switched on"
                    : left + " failed deliveries belong to targets that are not switched on");
        }
        if (events + deliveries + left == 0) {
            out.println("Nothing has failed.");
        }
        return events + deliveries > 0 ? OK : NOTHING;
    }

    private int retry(final String id, final PrintStream out) {
        final List<EventReport> events = lookUp(id, inbox::find, EventReport::source);
        final Optional<DeliveryReport> delivery = outbox.find(id);
        if (events.isEmpty() && delivery.isEmpty()) {
            return unknown(id, out);
        }
        boolean done = false;
        for (final EventReport event : events) {
            final boolean retried = inbox.retry(event);
            out.println(nameWithType(event) + ": "
                    + (retried ? "will be applied again" : state(event.state()) + ", not failed"));
            done |= retried;
        }
        if (delivery.isPresent()) {
            final boolean retried = outbox.retry(delivery.get());
            final String state = state(delivery.get().state());
            out.println("delivery " + printable(id) + ": " + (retried ? "will be sent again"
                    : "failed".equals(state) ? "the target is not switched on" : state + ", not failed"));
            done |= retried;
        }
        return done ? OK : NOTHING;
    }

    private int dismiss(final String id, final PrintStream out) {
        final List<String> done = new ArrayList<>();
        final List<String> refused = new ArrayList<>();
        for (final EventReport event : lookUp(id, inbox::find, EventReport::source)) {
            if (inbox.dismiss(event)) {
                done.add(nameWithType(event));
            } else {
                refused.add(nameWithType(event) + ": " + state(event.state()) + ", nothing to dismiss");
            }
        }
        outbox.find(id).ifPresent(delivery -> {
            final String name = "delivery " + printable(id);
            if (outbox.dismiss(delivery)) {
                done.add(name);
            } else {
                refused.add(name + ": " + state(delivery.state()) + ", nothing to dismiss");
            }
        });
        lookUp(id, ledger::problemsAbout, Problem::source).stream()
                // they are settled with what they are about
                .filter(problem -> !"event".equals(problem.kind()) && !"delivery".equals(problem.kind()))
                .forEach(problem -> {
                    if (ledger.dismiss(problem)) {
                        done.add(describe(problem));
                    } else {
                        refused.add(describe(problem) + ": not dismissed, it has just changed. Look at status again.");
                    }
                });
        if (done.isEmpty() && refused.isEmpty()) {
            return unknown(id, out);
        }
        done.forEach(what -> out.println(what + ": dismissed"));
        if (done.isEmpty()) {
            refused.forEach(out::println);
            return NOTHING;
        }
        out.println("No license was changed, nor what the Gateway knows about purchases and refunds.");
        return OK;
    }

    private static int unknown(final String id, final PrintStream out) {
        out.println("Nothing is known about " + printable(id));
        return NOTHING;
    }

    /** What has this id in any source; if there is nothing, the part before the first slash is taken for a source. */
    private static <T> List<T> lookUp(final String id, final Function<String, List<T>> find,
            final Function<T, String> source) {
        final List<T> found = find.apply(id);
        final int slash = id.indexOf('/');
        if (!found.isEmpty() || slash < 0) {
            return found;
        }
        return find.apply(id.substring(slash + 1)).stream()
                .filter(one -> id.substring(0, slash).equals(source.apply(one))).toList();
    }

    // how things are shown

    private static void section(final PrintStream out, final String title, final List<String> lines, final int total) {
        if (total > 0) {
            out.println("  " + title);
            list(out, lines.stream().map(line -> "    " + line).toList(), total);
        }
    }

    /** @param total how many there are, of which the lines are the newest */
    private static void list(final PrintStream out, final List<String> lines, final int total) {
        lines.forEach(out::println);
        if (total == 0) {
            out.println("None.");
        } else if (total > lines.size()) {
            out.println("... and " + (total - lines.size()) + " more");
        }
    }

    private static String describe(final EventReport event) {
        return time(event.received()) + " " + String.format("%-9s", state(event.state())) + " " + name(event) + " "
                + printable(event.type()) + (event.reason() == null ? "" : ": " + printable(event.reason()));
    }

    private static String describe(final DeliveryReport delivery) {
        return time(delivery.at()) + " " + String.format("%-9s", state(delivery.state())) + " "
                + printable(delivery.type()) + " " + printable(delivery.license()) + " " + printable(delivery.id())
                + (delivery.error() == null ? ""
                        : ": " + printable(delivery.error()) + ", " + many(delivery.attempts(), "try", "tries"));
    }

    private static String describe(final Problem problem) {
        return printable(problem.kind()) + " " + ("delivery".equals(problem.kind()) ? printable(problem.reference())
                : name(problem.source(), problem.reference())) + ": " + printable(problem.reason());
    }

    private static String nameWithType(final EventReport event) {
        return "event " + name(event) + " " + printable(event.type());
    }

    private static String name(final EventReport event) {
        return name(event.source(), event.id());
    }

    private static String name(final String source, final String id) {
        return printable(source) + "/" + printable(id);
    }

    /** The word for a state as it is stored. */
    private static String state(final String stored) {
        return "NEW".equals(stored) ? "waiting" : stored.toLowerCase(Locale.ROOT);
    }

    private static String orNone(final String value) {
        return value == null ? "unknown" : printable(value);
    }

    private static String many(final int count, final String one, final String more) {
        return count + " " + (count == 1 ? one : more);
    }

    private static String time(final Instant time) {
        return time.truncatedTo(ChronoUnit.SECONDS).toString();
    }
}
