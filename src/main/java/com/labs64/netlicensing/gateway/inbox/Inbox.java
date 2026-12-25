package com.labs64.netlicensing.gateway.inbox;

import static com.labs64.netlicensing.gateway.support.Jdbc.utc;
import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.time.Instant;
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
     * failed: then it is new again, with the content it has now.
     *
     * @throws IllegalArgumentException if an event has an id or a type that cannot be stored
     */
    public void save(final EventSource source, final List<Event> events) {
        events.forEach(Inbox::requireStorable);
        transaction.executeWithoutResult(status -> events.forEach(event -> save(source, event)));
        listener.run();
    }

    private static void requireStorable(final Event event) {
        if (event.id().length() > MAX_ID_LENGTH) {
            throw new IllegalArgumentException("event id is longer than " + MAX_ID_LENGTH + " characters");
        }
        // PostgreSQL has no such character
        if (event.id().indexOf('\0') >= 0 || event.type().indexOf('\0') >= 0) {
            throw new IllegalArgumentException("event id or type holds a null character");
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
            final Optional<Long> failed = jdbc.sql("""
                    SELECT id FROM event WHERE source = ? AND event_id = ? AND state = 'FAILED' FOR UPDATE
                    """).params(source.name(), event.id()).query(Long.class).optional();
            if (failed.isEmpty()) {
                LOG.info("source={} event={} type={} repeated: nothing changes", source.name(), mask(event.id()),
                        mask(event.type()));
                return;
            }
            jdbc.sql("UPDATE event SET type = ?, state = ?, reason = NULL, content = ? WHERE id = ?")
                    .params(event.type(), state, content, failed.get()).update();
            if (ignored) {
                ledger.resolve(problemKey(failed.get()));
            }
        }
        if (ignored) {
            LOG.info("source={} event={} type={} ignored: {}", source.name(), mask(event.id()), mask(event.type()),
                    event.skip() ? "skipped" : "no rule");
        }
    }

    /**
     * Applies the oldest new event that was not tried in this round. One that a lock or an outage of the database gets
     * in the way of stays new, so that it is tried again in the next round and does not hold up the others.
     *
     * @return false if there is none, which ends the round
     */
    public boolean applyNext() {
        final Optional<Stored> next = jdbc.sql("""
                SELECT id, source, event_id, type FROM event
                WHERE state = 'NEW' AND reason IS NULL AND id > ? ORDER BY id LIMIT 1
                """).param(tried).query((row, index) -> new Stored(row.getLong(1), row.getString(2),
                        row.getString(3), row.getString(4))).optional();
        tried = next.map(Stored::id).orElse(0L);
        next.ifPresent(event -> sources.find(event.source()).ifPresentOrElse(source -> apply(source, event),
                // not a failure: the event is fine and is applied once the source is back
                () -> giveUp(event, "NEW", "source not configured")));
        return next.isPresent();
    }

    /** Whether there are events to apply. Those whose source is not configured do not count. */
    public boolean hasNew() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM event WHERE state = 'NEW' AND reason IS NULL)")
                .query(Boolean.class).single();
    }

    /** Makes failed events new again, and those whose source was not configured. The settings may have changed. */
    public void retryFailed() {
        jdbc.sql("""
                UPDATE event SET state = 'NEW', reason = NULL
                WHERE state = 'FAILED' OR state = 'NEW' AND reason IS NOT NULL
                """).update();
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
                        ledger.resolve(problemKey(event.id()));
                    }));
        } catch (final EventFailedException e) {
            giveUp(event, "FAILED", e.getMessage());
        } catch (final RuntimeException e) {
            // the message may hold values of the event
            final String error = e.getClass().getSimpleName();
            if (isOutage(e)) {
                LOG.warn("source={} event={} type={} not applied yet: {}", event.source(), mask(event.eventId()),
                        mask(event.type()), error);
            } else {
                giveUp(event, "FAILED", error);
            }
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

    /** Leaves the event alone until the next start, or until the source sends it again, and says so. */
    private void giveUp(final Stored event, final String state, final String reason) {
        final String safeReason = mask(reason);
        transaction.executeWithoutResult(status -> {
            if (jdbc.sql("UPDATE event SET state = ?, reason = ? WHERE id = ? AND state = 'NEW'")
                    .params(state, safeReason, event.id()).update() == 1) {
                LOG.warn("source={} event={} type={} {}: {}", event.source(), mask(event.eventId()),
                        mask(event.type()), "FAILED".equals(state) ? "failed" : "waits", safeReason);
                ledger.report(new Problem(problemKey(event.id()), "event", event.source(), event.eventId(), safeReason),
                        true);
            }
        });
    }

    private static String problemKey(final long eventRow) {
        return "event:" + eventRow;
    }
}
