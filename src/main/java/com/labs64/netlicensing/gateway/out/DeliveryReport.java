package com.labs64.netlicensing.gateway.out;

import java.time.Instant;

/**
 * One change for one target, for operators.
 *
 * @param license masked; null if the change is about something else
 * @param error why the last attempt failed; null if it did not
 * @param at when the change happened
 */
public record DeliveryReport(long seq, String changeId, String target, String source, String type, String license,
        String state, int attempts, String error, Instant at) {

    /** What operators name it by. */
    public String id() {
        return changeId + "/" + target;
    }
}
