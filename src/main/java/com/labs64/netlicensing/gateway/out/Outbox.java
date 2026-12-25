package com.labs64.netlicensing.gateway.out;

import static com.labs64.netlicensing.gateway.support.Jdbc.utc;
import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.support.Backoff;
import com.labs64.netlicensing.gateway.support.Counts;
import com.labs64.netlicensing.gateway.support.Jdbc;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Passes on what the ledger recorded: one delivery for each target that wants a change, tried until it succeeds or a
 * week is over. The real license number only orders the deliveries; everything else comes from the masked change.
 */
@Component
public class Outbox {

    private static final Logger LOG = LoggerFactory.getLogger(Outbox.class);
    private static final Duration GIVE_UP_AFTER = Duration.ofDays(7);
    private static final int BATCH = 100;
    private static final String REPORT = """
            SELECT d.change_seq, c.id, d.target, c.fields, d.state, d.attempts, d.last_error
            FROM delivery d JOIN change_log c ON c.seq = d.change_seq
            """;
    private static final TypeReference<LinkedHashMap<String, Object>> FIELDS = new TypeReference<>() {
    };

    private final Targets targets;
    private final Ledger ledger;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final JsonMapper json = JsonMapper.builder().build();
    /** The targets that a delivery is running for. */
    private final Set<String> busy = ConcurrentHashMap.newKeySet();
    private volatile Runnable listener = () -> {
    };

    private record Recorded(long seq, Change change) {
    }

    /** @param firstAttempt null if there was none yet */
    private record Waiting(long seq, String target, Change change, int attempts, Instant firstAttempt) {
    }

    private record Abandoned(long seq, String target, String changeId, String source) {
    }

    public Outbox(final DataSource dataSource, final Targets targets, final Ledger ledger) {
        this.targets = targets;
        this.ledger = ledger;
        this.jdbc = Jdbc.client(dataSource);
        this.transaction = Jdbc.transaction(dataSource);
    }

    /** The names of all targets that deliveries can be made to. */
    public List<String> targets() {
        return targets.all().stream().map(ChangeTarget::name).toList();
    }

    /** @param newListener runs when there are deliveries to make, on the thread that did it */
    public void onDispatched(final Runnable newListener) {
        this.listener = newListener;
    }

    /** Records who has to hear about the changes that are new since the last time. */
    public void dispatch() {
        boolean wanted = false;
        List<Recorded> changes;
        do {
            changes = jdbc.sql("SELECT seq, fields FROM change_log WHERE NOT dispatched ORDER BY seq LIMIT ?")
                    .param(BATCH).query((row, index) -> new Recorded(row.getLong("seq"), change(row))).list();
            for (final Recorded recorded : changes) {
                wanted |= dispatch(recorded);
            }
        } while (changes.size() == BATCH);
        if (wanted) {
            listener.run();
        }
    }

    /** @return whether anybody wants to hear about it */
    private boolean dispatch(final Recorded recorded) {
        final List<ChangeTarget> receivers = targets.all().stream()
                .filter(target -> wants(target, recorded.change())).toList();
        transaction.executeWithoutResult(status -> {
            for (final ChangeTarget receiver : receivers) {
                jdbc.sql("""
                        INSERT INTO delivery (change_seq, target, state) VALUES (?, ?, 'WAITING')
                        ON CONFLICT DO NOTHING
                        """).params(recorded.seq(), receiver.name()).update();
            }
            jdbc.sql("UPDATE change_log SET dispatched = TRUE WHERE seq = ?").param(recorded.seq()).update();
        });
        return !receivers.isEmpty();
    }

    /** If that is not certain, the delivery is tried, so that its failure tells what is wrong. */
    private static boolean wants(final ChangeTarget target, final Change change) {
        try {
            return target.wants(change);
        } catch (final RuntimeException | Error e) {
            return true;
        }
    }

    /**
     * Makes the next delivery that is due: new ones first, then those to be tried again. One waits as long as an
     * earlier change of the same license does. No transaction is open meanwhile.
     *
     * @return false if there is none, or if one is running for this target
     */
    public boolean deliverNext(final String target, final Instant now) {
        final Optional<ChangeTarget> receiver = targets.find(target);
        if (receiver.isEmpty() || !busy.add(target)) {
            return false;
        }
        try {
            final Optional<Waiting> next = jdbc.sql("""
                    SELECT d.change_seq, d.target, c.fields, d.attempts, d.first_attempt_at
                    FROM delivery d JOIN change_log c ON c.seq = d.change_seq
                    WHERE d.target = :target AND d.state = 'WAITING'
                        AND (d.next_attempt_at IS NULL OR d.next_attempt_at <= :now)
                        AND NOT EXISTS (SELECT 1 FROM change_log o JOIN delivery e ON e.change_seq = o.seq
                            WHERE o.license = c.license AND o.seq < c.seq AND e.target = d.target
                                AND e.state = 'WAITING')
                    ORDER BY d.next_attempt_at NULLS FIRST, d.change_seq LIMIT 1
                    """).param("target", target).param("now", utc(now)).query(this::readWaiting).optional();
            next.ifPresent(delivery -> deliver(receiver.get(), delivery, now));
            return next.isPresent();
        } finally {
            busy.remove(target);
        }
    }

    private void deliver(final ChangeTarget receiver, final Waiting delivery, final Instant now) {
        final Change change = delivery.change();
        if (!wants(receiver, change)) {
            // its file has changed since
            end(delivery, "DISMISSED", now);
            LOG.info("target={} change={} type={} no longer wanted", delivery.target(), change.id(), change.type());
            return;
        }
        try {
            receiver.deliver(change);
        } catch (final DeliveryException e) {
            failed(delivery, mask(e.getMessage()), now);
            return;
        } catch (final RuntimeException | Error e) {
            // the message may hold anything
            failed(delivery, e.getClass().getSimpleName(), now);
            return;
        }
        end(delivery, "DONE", now);
        LOG.info("target={} change={} type={} delivered", delivery.target(), change.id(), change.type());
    }

    private void end(final Waiting delivery, final String state, final Instant now) {
        jdbc.sql("""
                UPDATE delivery SET state = ?, first_attempt_at = COALESCE(first_attempt_at, ?),
                    delivered_at = ?, next_attempt_at = NULL, last_error = NULL
                WHERE change_seq = ? AND target = ? AND state = 'WAITING'
                """).params(state, utc(now), "DONE".equals(state) ? utc(now) : null, delivery.seq(),
                        delivery.target()).update();
    }

    /** @param error a reason code, never the message of another exception */
    private void failed(final Waiting delivery, final String error, final Instant now) {
        final Change change = delivery.change();
        final int attempts = delivery.attempts() + 1;
        final Instant first = delivery.firstAttempt() == null ? now : delivery.firstAttempt();
        LOG.warn("target={} change={} type={} attempt={} failed: {}", delivery.target(), change.id(), change.type(),
                attempts, error);
        transaction.executeWithoutResult(status -> {
            jdbc.sql("""
                    UPDATE delivery SET attempts = ?, first_attempt_at = ?, next_attempt_at = ?, last_error = ?
                    WHERE change_seq = ? AND target = ? AND state = 'WAITING'
                    """).params(attempts, utc(first), utc(now.plus(Backoff.delay(attempts))), error, delivery.seq(),
                            delivery.target()).update();
            if (!now.isBefore(first.plus(GIVE_UP_AFTER))) {
                giveUp(new Abandoned(delivery.seq(), delivery.target(), change.id(), change.source()), error);
            }
        });
    }

    /**
     * Gives up the deliveries to targets that are no longer configured, a week after the change. Until then they
     * continue if the target comes back.
     */
    public void giveUpAbandoned(final Instant now) {
        final List<String> configured = targets();
        jdbc.sql("""
                SELECT d.change_seq, d.target, c.id, c.fields FROM delivery d JOIN change_log c ON c.seq = d.change_seq
                WHERE d.state = 'WAITING' AND c.created_at <= ? ORDER BY d.change_seq, d.target
                """).param(utc(now.minus(GIVE_UP_AFTER)))
                .query((row, index) -> new Abandoned(row.getLong("change_seq"), row.getString("target"),
                        row.getString("id"), (String) fields(row).get("source")))
                .list().stream().filter(delivery -> !configured.contains(delivery.target()))
                .forEach(delivery -> transaction.executeWithoutResult(
                        status -> giveUp(delivery, "target not configured")));
    }

    /** Reported, but not to other systems: the one that should hear about it may be the one that is broken. */
    private void giveUp(final Abandoned delivery, final String error) {
        if (jdbc.sql("""
                UPDATE delivery SET state = 'FAILED', next_attempt_at = NULL, last_error = ?
                WHERE change_seq = ? AND target = ? AND state = 'WAITING'
                """).params(error, delivery.seq(), delivery.target()).update() == 1) {
            final String reference = delivery.changeId() + "/" + delivery.target();
            ledger.report(new Problem(problemKey(reference), "delivery", delivery.source(), reference, error),
                    false);
        }
    }

    private static String problemKey(final String reference) {
        return "delivery:" + reference;
    }

    // what operators ask for

    /** All targets that are switched on, and those that still have deliveries; by name. */
    public List<TargetReport> reports() {
        final Set<String> enabled = Set.copyOf(targets());
        final Map<String, TargetReport> reports = new TreeMap<>();
        enabled.forEach(name -> reports.put(name, new TargetReport(name, true, new Counts(0, 0, 0), null)));
        jdbc.sql("""
                SELECT target, COUNT(CASE WHEN state = 'WAITING' THEN 1 END),
                    COUNT(CASE WHEN state = 'FAILED' THEN 1 END),
                    COUNT(CASE WHEN state NOT IN ('WAITING', 'FAILED') THEN 1 END), MAX(delivered_at)
                FROM delivery GROUP BY target
                """).query(row -> {
                    final String name = row.getString(1);
                    reports.put(name, new TargetReport(name, enabled.contains(name),
                            new Counts(row.getInt(2), row.getInt(3), row.getInt(4)),
                            instant(row.getObject(5, OffsetDateTime.class))));
                });
        return List.copyOf(reports.values());
    }

    public Optional<DeliveryReport> oldestWaiting() {
        return jdbc.sql(REPORT + "WHERE d.state = 'WAITING' ORDER BY d.change_seq LIMIT 1").query(this::readReport)
                .optional();
    }

    /** The deliveries about these licenses of the source, newest first. */
    public List<DeliveryReport> find(final String source, final Collection<String> licenses) {
        return licenses.isEmpty() ? List.of()
                : jdbc.sql(REPORT + "WHERE c.license IN (:licenses) ORDER BY d.change_seq DESC, d.target")
                        .param("licenses", licenses).query(this::readReport).list().stream()
                        .filter(delivery -> source.equals(delivery.source())).toList();
    }

    /** @param id as in {@link DeliveryReport#id} */
    public Optional<DeliveryReport> find(final String id) {
        final int slash = id.indexOf('/');
        return slash < 0 ? Optional.empty()
                : jdbc.sql(REPORT + "WHERE c.id = ? AND d.target = ?")
                        .params(id.substring(0, slash), id.substring(slash + 1)).query(this::readReport).optional();
    }

    /**
     * Makes a failed delivery wait again, with as much time as a new one. Later changes of the license may have been
     * delivered already.
     *
     * @return false if it has not failed, or if its target is not switched on
     */
    public boolean retry(final DeliveryReport delivery) {
        final boolean retried = targets.find(delivery.target()).isPresent() && transaction.execute(status -> {
            final boolean failed = jdbc.sql("""
                    UPDATE delivery SET state = 'WAITING', attempts = 0, first_attempt_at = NULL,
                        next_attempt_at = NULL, last_error = NULL
                    WHERE change_seq = ? AND target = ? AND state = 'FAILED'
                    """).params(delivery.seq(), delivery.target()).update() == 1;
            if (failed) {
                ledger.resolve(problemKey(delivery.id()));
            }
            return failed;
        });
        if (retried) {
            listener.run();
        }
        return retried;
    }

    /** @return how many deliveries have failed and wait again */
    public int retryAll() {
        return (int) jdbc.sql(REPORT + "WHERE d.state = 'FAILED' ORDER BY d.change_seq").query(this::readReport).list()
                .stream().filter(this::retry).count();
    }

    /** @return false if the delivery has not failed */
    public boolean dismiss(final DeliveryReport delivery) {
        return transaction.execute(status -> {
            final boolean failed = jdbc.sql("""
                    UPDATE delivery SET state = 'DISMISSED' WHERE change_seq = ? AND target = ? AND state = 'FAILED'
                    """).params(delivery.seq(), delivery.target()).update() == 1;
            if (failed) {
                ledger.resolve(problemKey(delivery.id()));
            }
            return failed;
        });
    }

    private DeliveryReport readReport(final ResultSet row, final int index) throws SQLException {
        final Change change = change(row);
        return new DeliveryReport(row.getLong("change_seq"), row.getString("id"), row.getString("target"),
                change.source(), change.type(), change.license(), row.getString("state"), row.getInt("attempts"),
                row.getString("last_error"), change.at());
    }

    /** Deletes the changes recorded by then that have nothing left to deliver. */
    public void deleteDelivered(final Instant before) {
        transaction.executeWithoutResult(status -> {
            jdbc.sql("""
                    DELETE FROM delivery WHERE change_seq IN
                        (SELECT c.seq FROM change_log c WHERE c.dispatched AND c.created_at <= ? AND NOT EXISTS
                            (SELECT 1 FROM delivery d WHERE d.change_seq = c.seq AND d.state IN ('WAITING', 'FAILED')))
                    """).param(utc(before)).update();
            // a delivery may have ended since: then its rows are still there, and the next time deletes them all
            jdbc.sql("""
                    DELETE FROM change_log WHERE dispatched AND created_at <= ? AND NOT EXISTS
                        (SELECT 1 FROM delivery d WHERE d.change_seq = change_log.seq)
                    """).param(utc(before)).update();
        });
    }

    private Waiting readWaiting(final ResultSet row, final int index) throws SQLException {
        return new Waiting(row.getLong("change_seq"), row.getString("target"), change(row), row.getInt("attempts"),
                instant(row.getObject("first_attempt_at", OffsetDateTime.class)));
    }

    private static Instant instant(final OffsetDateTime time) {
        return time == null ? null : time.toInstant();
    }

    private Change change(final ResultSet row) throws SQLException {
        return Change.of(fields(row));
    }

    private Map<String, Object> fields(final ResultSet row) throws SQLException {
        return json.readValue(row.getString("fields"), FIELDS);
    }
}
