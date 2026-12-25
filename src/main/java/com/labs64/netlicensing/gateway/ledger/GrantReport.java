package com.labs64.netlicensing.gateway.ledger;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * What is known about a purchase number of a source, for operators. The numbers are the real ones, so they have to be
 * masked when they are shown.
 *
 * @param grant null if only refunds have arrived
 * @param sync null without a grant
 * @param events the rows of the events that named the purchase, newest first
 */
public record GrantReport(String source, String number, Grant grant, int owed, Sync sync,
        Map<Integer, UnitState> units, List<Long> events) {

    /**
     * @param due whether there is something to do
     * @param lastError why the last one failed; null if it did not
     * @param next when it is due; null for at once
     */
    public record Sync(boolean due, String lastError, Instant next) {
    }
}
