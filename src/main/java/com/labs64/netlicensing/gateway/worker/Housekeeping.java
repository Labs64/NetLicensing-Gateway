package com.labs64.netlicensing.gateway.worker;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.inbox.Inbox;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.out.Outbox;

/** Once per hour: deletes what need not be kept any longer, and says how many problems are open. */
@Component
public class Housekeeping {

    private static final Logger LOG = LoggerFactory.getLogger(Housekeeping.class);
    private static final Duration INTERVAL = Duration.ofHours(1);

    private final Inbox inbox;
    private final Ledger ledger;
    private final Outbox outbox;
    private final Duration retention;
    private Instant next = Instant.MIN;

    /** @param retentionDays how long to keep the content of applied events, and delivered changes */
    public Housekeeping(final Inbox inbox, final Ledger ledger, final Outbox outbox,
            @Value("${gateway.event-retention}") final int retentionDays) {
        if (retentionDays < 1) {
            throw new IllegalArgumentException("GATEWAY_EVENT_RETENTION must be at least 1 day");
        }
        this.inbox = inbox;
        this.ledger = ledger;
        this.outbox = outbox;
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
        final Instant expired = now.minus(retention);
        inbox.deleteContent(expired);
        outbox.giveUpAbandoned(now);
        outbox.deleteDelivered(expired);
    }

    /** Numbers only, as the reference of a problem may say something about a buyer. */
    private void sumUpProblems() {
        final Map<String, Integer> problems = ledger.openProblemCounts();
        if (!problems.isEmpty()) {
            LOG.error("{} problems need attention: {}", problems.values().stream().mapToInt(Integer::intValue).sum(),
                    problems);
        }
    }
}
