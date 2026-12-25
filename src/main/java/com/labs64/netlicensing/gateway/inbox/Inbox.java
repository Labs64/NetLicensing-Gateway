package com.labs64.netlicensing.gateway.inbox;

import static com.labs64.netlicensing.gateway.support.Jdbc.utc;
import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.NonTransientDataAccessResourceException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.dao.UncategorizedDataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.support.Backoff;
import com.labs64.netlicensing.gateway.support.Counts;
import com.labs64.netlicensing.gateway.support.Jdbc;

import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps every event a source has sent, and applies the new ones to the ledger later. Any number of threads may save
 * events, but only one applies them.
 */
@Component
public class Inbox {

    private static final Logger LOG = LoggerFactory.getLogger(Inbox.class);
    private static final int MAX_ID_LENGTH = 500;
    private static final int MAX_TYPE_LENGTH = 200;
    /** How often an event is tried in a row before it is reported and has to wait longer. */
    private static final int ATTEMPTS_IN_A_ROW = 5;
    /** The SQL states of PostgreSQL for values beyond its limits, which Spring takes for an outage. */
    private static final String LIMIT_EXCEEDED = "54";
    /** Without the content, which can be large. */
    private static final String REPORT =
            "SELECT id, source, event_id, type, state, reason, received_at FROM event ";
    private static final TypeReference<LinkedHashMap<String, Object>> CONTENT = new TypeReference<>() {
    };

    private final EventSources sources;
    private final Ledger ledger;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    // escaped, as PostgreSQL does not take half a character, which a source may send after cutting a text
    private final JsonMapper json = JsonMapper.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();
    private volatile Runnable listener = () -> {
    };
    /** The last event tried in this round. */
    private long tried;

    private record Stored(long id, String source, String eventId, String type) {
    }

    public Inbox(final DataSource dataSource, final EventSources sources, final Ledger ledger) {
        this.sources = sources;
        this.ledger = ledger;
        this.jdbc = Jdbc.client(dataSource);
        this.transaction = Jdbc.transaction(dataSource);
    }

    /** @param newListener runs each time after events were saved, on the thread that did it */
    public void onSaved(final Runnable newListener) {
        this.listener = newListener;
    }

    /**
     * Saves all events of a request, or none if this fails. One that is known already changes nothing, unless it has
     * failed, or was ignored and no longer is: then it is new again, with the content it has now. One that is still
     * new is tried at once.
     *
     * @throws UnstorableEventException if an event has an id or a type that cannot be stored
     */
    public void save(final EventSource source, final List<Event> events) {
        events.forEach(Inbox::requireStorable);
        transaction.executeWithoutResult(status -> events.forEach(event -> save(source, event)));
        listener.run();
    }

    private static void requireStorable(final Event event) {
        if (event.id().length() > MAX_ID_LENGTH) {
            throw new UnstorableEventException("event id is longer than " + MAX_ID_LENGTH + " characters");
        }
        if (event.type().length() > MAX_TYPE_LENGTH) {
            throw new UnstorableEventException("event type is longer than " + MAX_TYPE_LENGTH + " characters");
        }
        // PostgreSQL has no such character
        if (event.id().indexOf('\0') >= 0 || event.type().indexOf('\0') >= 0) {
            throw new UnstorableEventException("event id or type holds a null character");
        }
    }

    private void save(final EventSource source, final Event event) {
        final boolean ignored = event.skip() || !source.handles(event.type());
        final String state = ignored ? "IGNORED" : "NEW";
        final String content = ignored ? null : json.writeValueAsString(event.raw());
        if (jdbc.sql("""
                INSERT INTO event (source, event_id, type, state, content, received_at) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """).params(source.name(), event.id(), event.type(), state, content, utc(Instant.now()))
                .update() == 0) {
            final Optional<Long> revived = jdbc.sql("""
                    SELECT id FROM event WHERE source = ? AND event_id = ? AND type = ? AND state IN ('FAILED', ?)
                    FOR UPDATE
                    """).params(source.name(), event.id(), event.type(), ignored ? "FAILED" : "IGNORED")
                    .query(Long.class).optional();
            if (revived.isEmpty()) {
                jdbc.sql("""
                        DELETE FROM event_retry WHERE event_row IN
                            (SELECT id FROM event WHERE source = ? AND event_id = ? AND type = ? AND state = 'NEW')
                        """).params(source.name(), event.id(), event.type()).update();
                logRepeated(source, event, content);
                return;
            }
            jdbc.sql("UPDATE event SET state = ?, reason = NULL, content = ? WHERE id = ?")
                    .params(state, content, revived.get()).update();
            if (ignored) {
                ledger.resolve(problemKey(revived.get()));
            }
        }
        if (ignored) {
            LOG.info("source={} event={} type={} ignored: {}", source.name(), mask(event.id()), mask(event.type()),
                    event.skip() ? "skipped" : "no rule");
        }
    }

    /** Another content under a known id may be an event that the source did not give an id of its own. */
    private void logRepeated(final EventSource source, final Event event, final String content) {
        final Optional<String> known = content == null ? Optional.empty() : jdbc.sql("""
                SELECT content FROM event WHERE source = ? AND event_id = ? AND type = ? AND content IS NOT NULL
                """).params(source.name(), event.id(), event.type()).query(String.class).optional();
        if (known.isPresent() && !content(known.get()).equals(content(content))) {
            LOG.warn("source={} event={} type={} repeated with other content: nothing changes", source.name(),
                    mask(event.id()), mask(event.type()));
        } else {
            LOG.info("source={} event={} type={} repeated: nothing changes", source.name(), mask(event.id()),
                    mask(event.type()));
        }
    }

    /**
     * Applies the oldest new event that was not tried in this round. One that a lock or an outage of the database gets
     * in the way of stays new, so that it is tried again in the next round and does not hold up the others. If that
     * goes on, it is reported and tried less often.
     *
     * @return false if there is none, which ends the round
     */
    public boolean applyNext() {
        final Optional<Stored> next = jdbc.sql("""
                SELECT id, source, event_id, type FROM event e
                WHERE state = 'NEW' AND reason IS NULL AND id > ? AND NOT EXISTS
                    (SELECT 1 FROM event_retry r WHERE r.event_row = e.id AND r.next_attempt_at > ?)
                ORDER BY id LIMIT 1
                """).params(tried, utc(Instant.now())).query((row, index) -> new Stored(row.getLong(1),
                        row.getString(2), row.getString(3), row.getString(4))).optional();
        tried = next.map(Stored::id).orElse(0L);
        next.ifPresent(event -> sources.find(event.source()).ifPresentOrElse(source -> apply(source, event),
                // not a failure: the event is fine and is applied once the source is back
                () -> giveUp(event, "NEW", "source not configured")));
        return next.isPresent();
    }

    /** Whether there are events to apply soon. Those reported as a problem do not count. */
    public boolean hasNew() {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM event e WHERE state = 'NEW' AND reason IS NULL AND NOT EXISTS
                    (SELECT 1 FROM event_retry r WHERE r.event_row = e.id AND r.next_attempt_at IS NOT NULL))
                """).query(Boolean.class).single();
    }

    /**
     * Makes failed events new again, and those whose source was not configured; those waiting for their next attempt
     * are tried at once. The settings may have changed.
     */
    public void retryFailed() {
        transaction.executeWithoutResult(status -> {
            jdbc.sql("""
                    UPDATE event SET state = 'NEW', reason = NULL
                    WHERE state = 'FAILED' OR state = 'NEW' AND reason IS NOT NULL
                    """).update();
            jdbc.sql("DELETE FROM event_retry").update();
        });
    }

    // what operators ask for

    public Counts counts() {
        return jdbc.sql("""
                SELECT COUNT(CASE WHEN state = 'NEW' THEN 1 END), COUNT(CASE WHEN state = 'FAILED' THEN 1 END),
                    COUNT(CASE WHEN state NOT IN ('NEW', 'FAILED') THEN 1 END)
                FROM event
                """).query((row, index) -> new Counts(row.getInt(1), row.getInt(2), row.getInt(3))).single();
    }

    public Optional<EventReport> oldestWaiting() {
        return jdbc.sql(REPORT + "WHERE state = 'NEW' ORDER BY id LIMIT 1").query(Inbox::readReport)
                .optional();
    }

    /** Newest first. */
    public List<EventReport> latest(final boolean onlyFailed, final int limit) {
        return jdbc.sql(REPORT + (onlyFailed ? "WHERE state = 'FAILED' " : "")
                + "ORDER BY id DESC LIMIT ?").param(limit).query(Inbox::readReport).list();
    }

    /** All with this id, of every source and type. */
    public List<EventReport> find(final String id) {
        return jdbc.sql(REPORT + "WHERE event_id = ? ORDER BY id DESC").param(id).query(Inbox::readReport)
                .list();
    }

    public Optional<EventReport> find(final long row) {
        return jdbc.sql(REPORT + "WHERE id = ?").param(row).query(Inbox::readReport).optional();
    }

    /**
     * Makes a failed event new again, so that the worker applies it.
     *
     * @return false if it has not failed
     */
    public boolean retry(final EventReport event) {
        return retried(jdbc.sql("UPDATE event SET state = 'NEW', reason = NULL WHERE id = ? AND state = 'FAILED'")
                .param(event.row()).update()) == 1;
    }

    /** @return how many events have failed and are new again */
    public int retryAll() {
        return retried(jdbc.sql("UPDATE event SET state = 'NEW', reason = NULL WHERE state = 'FAILED'").update());
    }

    private int retried(final int events) {
        if (events > 0) {
            listener.run();
        }
        return events;
    }

    /**
     * Settles an event that was reported as a problem, which is one that has failed, whose source is not configured or
     * that the database keeps refusing. It is never applied then. If the event is settled already, only a problem that
     * is left over from it is resolved.
     *
     * @return false if there was nothing of this to do
     */
    public boolean dismiss(final EventReport event) {
        return transaction.execute(status -> {
            final boolean dismissed = jdbc.sql("""
                    UPDATE event SET state = 'DISMISSED'
                    WHERE id = ? AND (state = 'FAILED' OR state = 'NEW' AND (reason IS NOT NULL OR EXISTS
                        (SELECT 1 FROM event_retry r WHERE r.event_row = event.id AND r.next_attempt_at IS NOT NULL)))
                    """).param(event.row()).update() == 1;
            if (dismissed) {
                jdbc.sql("DELETE FROM event_retry WHERE event_row = ?").param(event.row()).update();
            } else if (List.of("NEW", "FAILED").contains(jdbc.sql("SELECT state FROM event WHERE id = ?")
                    .param(event.row()).query(String.class).single())) {
                return false;
            }
            return ledger.resolve(problemKey(event.row())) || dismissed;
        });
    }

    private static EventReport readReport(final ResultSet row, final int index) throws SQLException {
        return new EventReport(row.getLong("id"), row.getString("source"), row.getString("event_id"),
                row.getString("type"), row.getString("state"), row.getString("reason"),
                row.getObject("received_at", OffsetDateTime.class).toInstant());
    }

    /**
     * Forgets the content of events that were applied or dismissed by then. The event itself stays, so that it is known
     * if it comes again.
     */
    public void deleteContent(final Instant before) {
        jdbc.sql("""
                UPDATE event SET content = NULL
                WHERE state IN ('APPLIED', 'DISMISSED') AND content IS NOT NULL
                    AND COALESCE(applied_at, received_at) <= ?
                """).param(utc(before)).update();
    }

    private void apply(final EventSource source, final Stored event) {
        try {
            transaction.executeWithoutResult(status -> jdbc.sql(
                    "SELECT content FROM event WHERE id = ? AND state = 'NEW' FOR UPDATE").param(event.id())
                    // none if another container has applied it by now
                    .query(String.class).optional().ifPresent(content -> {
                        source.apply(new Event(event.eventId(), event.type(), false, content(content)),
                                ledger.forEvent(event.id()));
                        if (status.isRollbackOnly()) {
                            throw new EventFailedException("the source ignored an error of the ledger");
                        }
                        jdbc.sql("UPDATE event SET state = 'APPLIED', applied_at = ? WHERE id = ?")
                                .params(utc(Instant.now()), event.id()).update();
                        endRetry(event);
                        ledger.resolve(problemKey(event.id()));
                    }));
        } catch (final EventFailedException e) {
            giveUp(event, "FAILED", e.getMessage());
        } catch (final RuntimeException e) {
            // the message may hold values of the event
            final String error = e.getClass().getSimpleName();
            if (isLimitExceeded(e)) {
                giveUp(event, "FAILED", "a value is too large");
            } else if (isOutage(e)) {
                LOG.warn("source={} event={} type={} not applied yet: {}", event.source(), mask(event.eventId()),
                        mask(event.type()), error);
                tryAgainLater(event);
            } else {
                giveUp(event, "FAILED", error);
            }
        } catch (final Error e) {
            // such as a StackOverflowError: the event would stay new for ever and end every round here
            giveUp(event, "FAILED", e.getClass().getSimpleName());
        }
    }

    private Map<String, Object> content(final String content) {
        return json.readValue(content, CONTENT);
    }

    /** Whether the database was the reason, so that the same event can be applied later. */
    private static boolean isOutage(final RuntimeException e) {
        return e instanceof TransientDataAccessException
                || e instanceof RecoverableDataAccessException
                || e instanceof NonTransientDataAccessResourceException
                || e instanceof UncategorizedDataAccessException
                || e instanceof TransactionException;
    }

    private static boolean isLimitExceeded(final RuntimeException e) {
        return e.getCause() instanceof SQLException cause && cause.getSQLState() != null
                && cause.getSQLState().startsWith(LIMIT_EXCEEDED);
    }

    /**
     * Fails in an outage, as nothing can be written then: so that does not count as an attempt. An operator may be
     * dismissing the event. The lock of its attempts makes one wait for the other, as {@link #dismiss} deletes them
     * before it resolves the problem. The lock of the event would not do: it may be what the attempt has failed on.
     */
    private void tryAgainLater(final Stored event) {
        transaction.executeWithoutResult(status -> {
            final int attempts = 1 + jdbc.sql("SELECT attempts FROM event_retry WHERE event_row = ? FOR UPDATE")
                    .param(event.id()).query(Integer.class).optional().orElse(0);
            if (!"NEW".equals(jdbc.sql("SELECT state FROM event WHERE id = ?").param(event.id())
                    .query(String.class).single())) {
                return;
            }
            final OffsetDateTime next = attempts < ATTEMPTS_IN_A_ROW ? null
                    : utc(Instant.now().plus(Backoff.delay(attempts - ATTEMPTS_IN_A_ROW + 1)));
            // not deleted and inserted: whoever waits to delete the row would not see the new one
            if (jdbc.sql("UPDATE event_retry SET attempts = ?, next_attempt_at = ? WHERE event_row = ?")
                    .params(attempts, next, event.id()).update() == 0) {
                jdbc.sql("""
                        INSERT INTO event_retry (event_row, attempts, next_attempt_at) VALUES (?, ?, ?)
                        ON CONFLICT DO NOTHING
                        """).params(event.id(), attempts, next).update();
            }
            if (next != null) {
                ledger.report(problem(event, "cannot be applied, will be tried again"), true);
            }
        });
    }

    private void endRetry(final Stored event) {
        jdbc.sql("DELETE FROM event_retry WHERE event_row = ?").param(event.id()).update();
    }

    /** Leaves the event alone until the next start, or until the source sends it again, and says so. */
    private void giveUp(final Stored event, final String state, final String reason) {
        final String safeReason = mask(reason);
        transaction.executeWithoutResult(status -> {
            if (jdbc.sql("UPDATE event SET state = ?, reason = ? WHERE id = ? AND state = 'NEW'")
                    .params(state, safeReason, event.id()).update() == 1) {
                LOG.warn("source={} event={} type={} {}: {}", event.source(), mask(event.eventId()),
                        mask(event.type()), "FAILED".equals(state) ? "failed" : "waits", safeReason);
                endRetry(event);
                ledger.report(problem(event, safeReason), true);
            }
        });
    }

    private static Problem problem(final Stored event, final String reason) {
        return new Problem(problemKey(event.id()), "event", event.source(), event.eventId(), reason);
    }

    private static String problemKey(final long eventRow) {
        return "event:" + eventRow;
    }
}
