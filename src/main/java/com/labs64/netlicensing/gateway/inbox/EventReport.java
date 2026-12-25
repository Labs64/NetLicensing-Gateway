package com.labs64.netlicensing.gateway.inbox;

import java.time.Instant;

/**
 * A saved event without its content, for operators. The id is the real one, so it has to be masked when it is shown.
 *
 * @param row what the ledger knows the event by
 * @param reason why it failed, or waits for more than its turn; null if it does neither
 */
public record EventReport(long row, String source, String id, String type, String state, String reason,
        Instant received) {
}
