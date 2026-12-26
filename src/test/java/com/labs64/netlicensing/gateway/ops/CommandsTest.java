package com.labs64.netlicensing.gateway.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.labs64.netlicensing.gateway.inbox.ExampleInbox;
import com.labs64.netlicensing.gateway.ledger.GrantRequest;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;
import com.labs64.netlicensing.gateway.out.FakeTarget;
import com.labs64.netlicensing.gateway.out.Outbox;
import com.labs64.netlicensing.gateway.sync.GrantSync;

abstract class CommandsTest {

    private static final Duration WEEK = Duration.ofDays(7);

    private final InMemoryLicensing nlic = new InMemoryLicensing();
    private final FakeTarget crm = new FakeTarget("crm");
    private final List<String> woken = new ArrayList<>();
    private DataSource database;
    private JdbcClient jdbc;
    private ExampleInbox shop;
    private Ledger ledger;
    private Outbox outbox;
    private String output;

    abstract DataSource database();

    @BeforeEach
    void open() {
        database = database();
        jdbc = JdbcClient.create(database);
        ledger = new Ledger(database);
        restart("a=E1", crm);
    }

    /** With other settings. */
    private void restart(final String products, final FakeTarget... targets) {
        shop = new ExampleInbox(database, products);
        shop.inbox.onSaved(() -> woken.add("worker"));
        outbox = FakeTarget.outbox(database, targets);
        outbox.onDispatched(() -> woken.add("targets"));
    }

    private int run(final String... args) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final int code = new Commands(shop.inbox, ledger, outbox).run(List.of(args),
                new PrintStream(bytes, true, StandardCharsets.UTF_8));
        output = bytes.toString(StandardCharsets.UTF_8);
        return code;
    }

    /** What the worker does until nothing is left for now. */
    private void work() {
        work(Instant.now());
    }

    private void work(final Instant now) {
        shop.applyAll();
        final GrantSync sync = new GrantSync(ledger, nlic, ExampleInbox.accounts());
        while (sync.syncNext(now) || sync.adoptNext(now)) {
            // goes on with the next one
        }
        ledger.reportWaiting();
        outbox.dispatch();
        while (outbox.deliverNext("crm", now)) {
            // goes on with the next one
        }
    }

    /** A purchase whose only delivery was given up. */
    private String failedDelivery() {
        crm.failure = "HTTP 410";
        shop.buy("o1", "a", 1);
        final Instant start = Instant.now();
        work(start);
        work(start.plus(WEEK));
        crm.failure = null;
        woken.clear();
        assertThat(deliveries()).containsExactly("FAILED");
        return jdbc.sql("SELECT id FROM change_log").query(String.class).single() + "/crm";
    }

    private List<String> deliveries() {
        return jdbc.sql("SELECT state FROM delivery ORDER BY change_seq").query(String.class).list();
    }

    private List<String> events() {
        return jdbc.sql("SELECT state FROM event ORDER BY id").query(String.class).list();
    }

    private void event(final String source, final String id, final String type, final String state,
            final String reason) {
        jdbc.sql("""
                INSERT INTO event (source, event_id, type, state, reason, content, received_at)
                VALUES (?, ?, ?, ?, ?, '{}', CURRENT_TIMESTAMP)
                """).params(source, id, type, state, reason).update();
    }

    private String lineWith(final String text) {
        return output.lines().filter(line -> line.contains(text)).findFirst()
                .orElseThrow(() -> new AssertionError("no '" + text + "' in:\n" + output));
    }

    private static String words(final String line) {
        return line.strip().replaceAll(" +", " ");
    }

    // status

    @Test
    void statusOfAGatewayThatHasDoneNothing() {
        assertThat(run("status")).isZero();

        assertThat(words(lineWith("events"))).isEqualTo("events 0 0 0 -");
        assertThat(words(lineWith("purchases"))).isEqualTo("purchases 0 0 0 -");
        assertThat(words(lineWith("deliveries"))).isEqualTo("deliveries 0 0 0 -");
        assertThat(output).contains("Nothing needs attention.");
    }

    @Test
    void statusCountsAndShowsTheOldestAndWhatNeedsAttention() {
        shop.buy("o1", "a", 1);
        shop.buy("o2", "unmapped", 1);
        work();
        nlic.offline = true;
        shop.buy("o3", "a", 1);
        work();
        shop.buy("o4", "a", 1);
        shop.inbox.applyNext();
        shop.buy("o5", "a", 1);
        shop.buy("o6", "a", 1);

        assertThat(run("status")).isEqualTo(3);

        assertThat(words(lineWith("events"))).matches("events 2 1 3 \\S+Z example/purchase-o5-a");
        assertThat(words(lineWith("purchases"))).matches("purchases 1 1 1 \\S+Z example/o3-a");
        // the license, and that an event has failed
        assertThat(words(lineWith("deliveries"))).isEqualTo("deliveries 0 0 2 -");
        assertThat(words(lineWith("unmapped product")))
                .isEqualTo("event example/purchase-o2-unmapped: unmapped product unmapped");
        assertThat(output).contains("Needs attention: 1");
    }

    @Test
    void statusShowsWaitingAndFailedDeliveries() {
        final String id = failedDelivery();
        crm.failure = "Timeout";
        shop.buy("o2", "a", 1);
        work();

        assertThat(run("status")).isEqualTo(3);

        assertThat(words(lineWith("deliveries"))).matches("deliveries 1 1 0 \\S+Z \\S+/crm");
        assertThat(words(lineWith("HTTP 410"))).isEqualTo("delivery " + id + ": HTTP 410");
    }

    // events

    @Test
    void eventsAreListedNewestFirst() {
        shop.buy("o1", "a", 1);
        shop.buy("o2", "unmapped", 1);
        shop.applyAll();
        shop.receive("event=unknown&order_id=o3&product=a");
        shop.buy("o4", "a", 1);

        assertThat(run("events")).isZero();
        assertThat(output.lines().map(line -> words(line).replaceFirst("^\\S+Z ", ""))).containsExactly(
                "waiting example/purchase-o4-a purchase",
                "ignored example/unknown-o3-a unknown",
                "failed example/purchase-o2-unmapped purchase: unmapped product unmapped",
                "applied example/purchase-o1-a purchase");

        assertThat(run("events", "--failed")).isZero();
        assertThat(output.lines()).singleElement().asString().contains("purchase-o2-unmapped");
    }

    @Test
    void withoutEventsTheListSaysSo() {
        assertThat(run("events")).isZero();
        assertThat(output).isEqualTo("None.\n");
    }

    @Test
    void listsEndAfter100Lines() {
        for (int n = 1; n <= 103; n++) {
            event("example", "e" + n, "t", "FAILED", "r");
            ledger.report(new Problem("k" + n, "sync", "example", "p" + n, "r"), false);
            jdbc.sql("UPDATE problem SET since = ? WHERE problem_key = ?")
                    .params(Instant.now().plusSeconds(n).atOffset(ZoneOffset.UTC), "k" + n).update();
        }

        run("events", "--failed");
        assertThat(output.lines()).hasSize(101).last().isEqualTo("... and 3 more");
        assertThat(output).contains("e103 ", "e4 ").doesNotContain("e3 ");

        run("status");
        assertThat(output).contains("Needs attention: 103", "... and 3 more", "p103:", "p4:").doesNotContain("p3:");
    }

    @Test
    void thePartsOfALargePurchaseAreLimitedToo() {
        shop.buy("o1", "a", 150);
        work();

        run("explain", "o1-a");

        assertThat(output.lines().filter(line -> line.contains("... and 50 more"))).hasSize(2);
        assertThat(output).contains("o1-a-150 active").doesNotContain("o1-a-50 active");
    }

    // explain

    @Test
    void explainFindsAPurchaseByItsNumberAndByALicense() {
        shop.buy("o1", "a", 3);
        work();
        shop.refund("o1", "a");
        work();

        assertThat(run("explain", "o1-a")).isZero();
        final String byNumber = output;
        assertThat(run("explain", "o1-a-2")).isZero();
        assertThat(output).isEqualTo(byNumber);

        assertThat(output).startsWith("example/o1-a\n").contains("customer c1", "product a", "template E1",
                "3 bought, 0 owed", "in line with NetLicensing", "o1-a-2 inactive");
        assertThat(words(lineWith("purchase-o1-a"))).matches("\\S+Z applied example/purchase-o1-a purchase");
        assertThat(words(lineWith("refund-o1-a"))).matches("\\S+Z applied example/refund-o1-a refund");
        assertThat(output.lines().filter(line -> line.contains("license.created"))).hasSize(3);
        assertThat(output.lines().filter(line -> line.contains("license.deactivated o1-a-2")))
                .singleElement().asString().contains(" done ").endsWith("/crm");

        assertThat(run("explain", "o1-a-4")).as("never bought").isEqualTo(1);
        assertThat(output).contains("Nothing is known about o1-a-4");
    }

    @Test
    void explainShowsWhyALicenseIsMissing() {
        nlic.offline = true;
        shop.buy("o1", "a", 1);
        work();

        assertThat(run("explain", "o1-a")).isZero();

        assertThat(output).contains("sync failed 1 time, last with Timeout, next try ").doesNotContain("active");
    }

    @Test
    void explainShowsARefundWithoutItsPurchase() {
        shop.refund("o1", "a");
        work();

        assertThat(run("explain", "o1-a")).isZero();

        assertThat(output).contains("example/o1-a", "no purchase", "refund-o1-a", "purchase not found");
    }

    @Test
    void explainShowsTheSameNumberOfSeveralSourcesUnlessOneIsNamed() {
        shop.buy("o1", "a", 1);
        shop.applyAll();
        ledger.grant(new GrantRequest("billing", "o1-a", "c9", "a", "E1", Map.of(), 1, true));

        assertThat(run("explain", "o1-a")).isZero();
        assertThat(output).contains("example/o1-a\n", "billing/o1-a\n");

        assertThat(run("explain", "billing/o1-a-1")).isZero();
        assertThat(output).contains("billing/o1-a\n", "c9").doesNotContain("example/o1-a\n");

        assertThat(run("explain", "other/o1-a")).isEqualTo(1);
    }

    // targets

    @Test
    void targetsShowsEachWithItsLastSuccess() {
        restart("a=E1", crm, new FakeTarget("chat"));
        final String none = "none on record";
        assertThat(run("targets")).isZero();
        assertThat(lineWith("crm")).endsWith(none);

        shop.buy("o1", "a", 1);
        work();
        run("targets");

        assertThat(words(lineWith("crm"))).matches("crm 0 0 \\d{4}-\\S+Z");
        assertThat(words(lineWith("chat"))).isEqualTo("chat 1 0 " + none);

        restart("a=E1", crm);
        run("targets");
        assertThat(lineWith("chat")).endsWith("(not switched on)");
    }

    @Test
    void withoutTargetsTheListSaysSo() {
        restart("a=E1");
        assertThat(run("targets")).isZero();
        assertThat(output).isEqualTo("None.\n");
    }

    // retry

    @Test
    void aFailedEventIsAppliedAgainByTheWorker() {
        shop.buy("o1", "b", 1);
        work();
        restart("b=E2", crm);
        woken.clear();

        assertThat(run("retry", "purchase-o1-b")).isZero();

        assertThat(output).contains("example/purchase-o1-b purchase: will be applied again");
        assertThat(events()).as("not applied by the command").containsExactly("NEW");
        assertThat(woken).containsExactly("worker");
        work();
        assertThat(events()).containsExactly("APPLIED");
        assertThat(nlic.activeLicenses()).containsExactly("o1-b-1");
        assertThat(run("status")).isZero();
    }

    @Test
    void whatHasNotFailedIsNotRetried() {
        shop.buy("o1", "a", 1);
        work();
        woken.clear();

        assertThat(run("retry", "purchase-o1-a")).isEqualTo(1);
        assertThat(output).contains("example/purchase-o1-a purchase: applied, not failed");
        final String delivered = jdbc.sql("SELECT id FROM change_log").query(String.class).single() + "/crm";
        assertThat(run("retry", delivered)).isEqualTo(1);
        assertThat(output).contains(delivered + ": done, not failed");
        assertThat(run("retry", "nothing")).isEqualTo(1);
        assertThat(output).contains("Nothing is known about nothing");
        assertThat(run("retry", "--failed")).isEqualTo(1);
        assertThat(output).contains("Nothing has failed.");
        assertThat(woken).isEmpty();
        assertThat(events()).containsExactly("APPLIED");
        assertThat(deliveries()).containsExactly("DONE");
    }

    @Test
    void anIdStandsForEveryTypeAndSourceUnlessOneIsNamed() {
        event("example", "e1", "paid", "FAILED", "r");
        event("example", "e1", "refunded", "APPLIED", null);
        event("other", "e1", "paid", "FAILED", "r");
        event("other", "e2", "paid", "FAILED", "r");

        assertThat(run("retry", "other/e1")).isZero();
        assertThat(events()).containsExactly("FAILED", "APPLIED", "NEW", "FAILED");

        assertThat(run("retry", "e1")).isZero();
        assertThat(events()).containsExactly("NEW", "APPLIED", "NEW", "FAILED");
        assertThat(output.lines()).containsExactlyInAnyOrder("event example/e1 paid: will be applied again",
                "event example/e1 refunded: applied, not failed", "event other/e1 paid: waiting, not failed");
    }

    @Test
    void anIdMayHoldASlash() {
        event("example", "a/b", "paid", "FAILED", "r");

        assertThat(run("retry", "a/b")).isZero();
        assertThat(events()).containsExactly("NEW");
    }

    @Test
    void aFailedDeliveryStartsAnew() {
        final String id = failedDelivery();

        assertThat(run("retry", id)).isZero();

        assertThat(output).contains(id + ": will be sent again");
        assertThat(woken).containsExactly("targets");
        assertThat(jdbc.sql("SELECT state, attempts, first_attempt_at, next_attempt_at, last_error FROM delivery")
                .query().singleRow()).containsEntry("state", "WAITING").containsEntry("attempts", 0)
                .containsEntry("first_attempt_at", null).containsEntry("next_attempt_at", null)
                .containsEntry("last_error", null);
        assertThat(ledger.problems()).isEmpty();
        crm.failure = "HTTP 410";
        final Instant later = Instant.now().plus(WEEK).plus(WEEK);
        work(later);
        assertThat(deliveries()).as("has 7 days again").containsExactly("WAITING");
        work(later.plus(WEEK));
        assertThat(ledger.problems()).as("reported anew").hasSize(1);
        crm.failure = null;
        run("retry", id);
        work();
        assertThat(crm.heard()).containsExactly("license.created o1-a-1");
    }

    @Test
    void aDeliveryToATargetThatIsNotSwitchedOnStaysFailed() {
        final String id = failedDelivery();
        restart("a=E1");

        assertThat(run("retry", id)).isEqualTo(1);
        assertThat(output).contains("the target is not switched on");
        assertThat(run("retry", "--failed")).isEqualTo(1);
        assertThat(output).contains("1 failed delivery belongs to a target that is not switched on");
        assertThat(deliveries()).containsExactly("FAILED");
        assertThat(ledger.problems()).hasSize(1);
    }

    @Test
    void everythingThatFailedIsRetriedAtOnce() {
        failedDelivery();
        shop.buy("o2", "b", 1);
        shop.buy("o3", "b", 1);
        shop.applyAll();
        woken.clear();

        assertThat(run("retry", "--failed")).isZero();

        assertThat(output).contains("2 events will be applied again", "1 delivery will be sent again");
        assertThat(events()).containsExactly("APPLIED", "NEW", "NEW");
        assertThat(deliveries()).containsExactly("WAITING");
        assertThat(ledger.problems()).extracting(Problem::kind).as("until they are applied")
                .containsExactly("event", "event");
        assertThat(woken).containsExactlyInAnyOrder("worker", "targets");
    }

    // dismiss

    @Test
    void aDismissedEventIsNoLongerReported() {
        shop.buy("o1", "b", 1);
        work();

        assertThat(run("dismiss", "purchase-o1-b")).isZero();

        assertThat(output).contains("example/purchase-o1-b purchase: dismissed", "No license was changed");
        assertThat(events()).containsExactly("DISMISSED");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM problem").query(Integer.class).single()).isZero();
        assertThat(run("status")).isZero();
        assertThat(words(lineWith("events"))).isEqualTo("events 0 0 1 -");
        assertThat(run("dismiss", "purchase-o1-b")).isEqualTo(1);
        assertThat(output).contains("dismissed, nothing to dismiss").doesNotContain("No license");
    }

    @Test
    void anEventWhoseSourceIsGoneCanBeDismissedButNotOneThatOnlyWaits() {
        event("gone", "e1", "paid", "NEW", null);
        event("gone", "e2", "paid", "NEW", null);
        shop.inbox.applyNext();
        assertThat(ledger.problems()).extracting(Problem::reason).containsExactly("source not configured");

        assertThat(run("dismiss", "e1")).isZero();
        assertThat(run("dismiss", "e2")).isEqualTo(1);

        assertThat(output).contains("gone/e2 paid: waiting, nothing to dismiss");
        assertThat(events()).containsExactly("DISMISSED", "NEW");
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void anEventThatTheDatabaseKeepsRefusingCanBeDismissed() {
        event("example", "e1", "paid", "NEW", null);
        final long row = jdbc.sql("SELECT id FROM event").query(Long.class).single();
        jdbc.sql("INSERT INTO event_retry (event_row, attempts, next_attempt_at) VALUES (?, 5, CURRENT_TIMESTAMP)")
                .param(row).update();
        ledger.report(new Problem("event:" + row, "event", "example", "e1", "cannot be applied"), false);

        assertThat(run("dismiss", "e1")).isZero();

        assertThat(events()).containsExactly("DISMISSED");
        assertThat(ledger.problems()).isEmpty();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM event_retry").query(Integer.class).single()).isZero();
    }

    @Test
    void aProblemLeftOverFromASettledEventCanBeDismissed() {
        shop.buy("o1", "a", 1);
        work();
        final long row = jdbc.sql("SELECT id FROM event").query(Long.class).single();
        ledger.report(new Problem("event:" + row, "event", "example", "purchase-o1-a", "cannot be applied"), false);

        assertThat(run("dismiss", "purchase-o1-a")).isZero();

        assertThat(events()).containsExactly("APPLIED");
        assertThat(ledger.problems()).isEmpty();
        assertThat(run("dismiss", "purchase-o1-a")).isEqualTo(1);
    }

    @Test
    void aDismissedDeliveryIsNoLongerReported() {
        final String id = failedDelivery();

        assertThat(run("dismiss", id)).isZero();

        assertThat(output).contains(id + ": dismissed");
        assertThat(deliveries()).containsExactly("DISMISSED");
        assertThat(ledger.problems()).isEmpty();
        assertThat(run("status")).isZero();
        assertThat(run("retry", id)).isEqualTo(1);
    }

    @Test
    void aRefundWithoutItsPurchaseCanBeDismissedByItsReference() {
        shop.refund("o1", "a");
        shop.refund("o2", "a");
        work();
        assertThat(run("status")).isEqualTo(3);
        assertThat(output).contains("waiting example/o1-a: purchase not found");

        assertThat(run("dismiss", "example/o1-a")).isZero();

        assertThat(output).contains("waiting example/o1-a: purchase not found: dismissed");
        ledger.reportWaiting();
        assertThat(ledger.problems()).extracting(Problem::reference).containsExactly("o2-a");
        assertThat(run("dismiss", "o1-a")).as("dismissed already").isEqualTo(1);

        // the refund still counts
        shop.buy("o1", "a", 1);
        work();
        assertThat(nlic.activeLicenses()).isEmpty();
    }

    @Test
    void aProblemWhoseReasonChangesMeanwhileIsNotDismissed() {
        ledger = new Ledger(database) {
            @Override
            public List<Problem> problemsAbout(final String reference) {
                final List<Problem> seen = super.problemsAbout(reference);
                report(new Problem("sync:s:o1", "sync", "s", "o1", "another reason"), false);
                return seen;
            }
        };
        ledger.report(new Problem("sync:s:o1", "sync", "s", "o1", "Timeout"), false);

        assertThat(run("dismiss", "o1")).isEqualTo(1);

        assertThat(output).contains("sync s/o1: Timeout: not dismissed").doesNotContain("No license");
        assertThat(ledger.problems()).extracting(Problem::reason).containsExactly("another reason");
    }

    // buyer data

    @Test
    void noOutputHoldsBuyerDataOrControlCharacters() {
        shop.receive("event=purchase&customer_id=jane@x.test&order_id=jane@x.test&product=a&name=Jane+Doe");
        shop.receive("event=purchase&customer_id=c2&order_id=o2&product=jane@x.test&name=Jane+Doe");
        shop.receive("event=refund&order_id=doe@x.test&product=a&name=Jane+Doe");
        shop.receive("event=purchase&customer_id=c3%1b%5B31m&order_id=o3%1b%5B2J%0Aevil%C2%9B%E2%80%AE&product=b");
        crm.failure = "HTTP 410";
        work();
        work(Instant.now().plus(WEEK).plusSeconds(3600));
        final List<List<String>> commands = List.of(List.of("status"), List.of("events"), List.of("events", "--failed"),
                List.of("targets"), List.of("explain", "jane@x.test-a"), List.of("explain", "jane@x.test-a-1"),
                List.of("explain", "doe@x.test-a"), List.of("explain", "nobody@x.test"),
                List.of("retry", "nobody@x.test"),
                List.of("retry", "purchase-o2-jane@x.test"), List.of("retry", "purchase-jane@x.test-a"),
                List.of("dismiss", "doe@x.test-a"), List.of("dismiss", "purchase-o3\u001b[2J\nevil\u009b\u202e-b"),
                List.of("dismiss", "nobody\u001b[31m@x.test"));

        final List<Integer> codes = new ArrayList<>();
        final StringBuilder all = new StringBuilder();
        for (final List<String> command : commands) {
            codes.add(run(command.toArray(String[]::new)));
            all.append(output);
        }

        assertThat(codes).as("the real values are found").containsExactly(3, 0, 0, 0, 0, 0, 0, 1, 1, 0, 1, 0, 0, 1);
        assertThat(all.toString()).contains("***", "o3[2J_evil-b").doesNotContainIgnoringCase("jane", "doe", "@")
                .matches("[\\x20-\\x7e\\n]*");
    }

    /** It stands for any address, so nobody can say which problem is meant. */
    @Test
    void aMaskedReferenceIsNoId() {
        shop.receive("event=refund&order_id=doe@x.test&product=a");
        shop.receive("event=refund&order_id=roe@x.test&product=a");
        work();

        assertThat(run("dismiss", "***")).isEqualTo(1);

        assertThat(output).contains("real one");
        assertThat(ledger.problems()).hasSize(2);
    }

    // use

    @ParameterizedTest
    @ValueSource(strings = { "", "help", "status now", "events --all", "explain", "explain a b", "targets crm", "retry",
            "retry --all", "dismiss", "dismiss --failed", "explain ''" })
    void anythingElsePrintsTheList(final String line) {
        final String[] args = line.isEmpty() ? new String[0] : line.replace("''", "").split(" ", -1);

        assertThat(run(args)).isEqualTo(1);

        assertThat(output).contains("status", "events [--failed]", "explain <number>", "targets", "retry <id>",
                "retry --failed", "dismiss <id>");
    }

    @Test
    void aLicenseTakenOverWithoutItsPurchaseIsExplained() {
        nlic.licensees.put("c1", new HashMap<>());
        nlic.createLicense(null, "c1", "E1", "o1-a-1", Map.of());
        shop.refund("o1", "a");
        work();

        assertThat(run("explain", "o1-a")).isZero();
        assertThat(output).contains("taken over from NetLicensing", "o1-a-1 inactive");
    }
}
