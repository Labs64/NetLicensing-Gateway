package com.labs64.netlicensing.gateway.worker;

import static com.labs64.netlicensing.gateway.support.Jdbc.utc;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.TreeMap;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.labs64.netlicensing.gateway.support.Jdbc;

/** Once per hour: deletes what need not be kept any longer, and says how many problems are open. */
@Component
public class Housekeeping {

    private static final Logger LOG = LoggerFactory.getLogger(Housekeeping.class);
    private static final Duration INTERVAL = Duration.ofHours(1);

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Duration retention;
    private Instant next = Instant.MIN;

    /** @param retentionDays how long to keep the content of applied events, and delivered changes */
    public Housekeeping(final DataSource dataSource, @Value("${gateway.event-retention}") final int retentionDays) {
        this.jdbc = Jdbc.client(dataSource);
        this.transaction = Jdbc.transaction(dataSource);
        this.retention = Duration.ofDays(retentionDays);
    }

    /** Can be called at any time; does nothing within an hour of the last time. */
    public void run(final Instant now) {
        if (now.isBefore(next)) {
            return;
        }
        // first, so that an error here does not keep the caller from its other work
        next = now.plus(INTERVAL);
        sumUpProblems();
        final OffsetDateTime expired = utc(now.minus(retention));
        deleteContent(expired);
        deleteChanges(expired);
    }

    /** Numbers only, as the reference of a problem may say something about a buyer. */
    private void sumUpProblems() {
        final Map<String, Integer> problems = new TreeMap<>();
        jdbc.sql("SELECT kind, COUNT(*) FROM problem WHERE NOT dismissed GROUP BY kind").query(row -> {
            problems.put(row.getString(1), row.getInt(2));
        });
        if (!problems.isEmpty()) {
            LOG.error("{} problems need attention: {}", problems.values().stream().mapToInt(Integer::intValue).sum(),
                    problems);
        }
    }

    /** The event itself stays, so that it is known if it comes again. */
    private void deleteContent(final OffsetDateTime expired) {
        jdbc.sql("""
                UPDATE event SET content = NULL
                WHERE state IN ('APPLIED', 'DISMISSED') AND content IS NOT NULL
                    AND COALESCE(applied_at, received_at) <= ?
                """).param(expired).update();
    }

    private void deleteChanges(final OffsetDateTime expired) {
        final String delivered = """
                (SELECT c.seq FROM change_log c WHERE c.dispatched AND c.created_at <= ? AND NOT EXISTS
                    (SELECT 1 FROM delivery d WHERE d.change_seq = c.seq AND d.state IN ('WAITING', 'FAILED')))
                """;
        transaction.executeWithoutResult(status -> {
            jdbc.sql("DELETE FROM delivery WHERE change_seq IN " + delivered).param(expired).update();
            jdbc.sql("DELETE FROM change_log WHERE seq IN " + delivered).param(expired).update();
        });
    }
}
