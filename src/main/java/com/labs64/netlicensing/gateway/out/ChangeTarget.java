package com.labs64.netlicensing.gateway.out;

import java.time.Duration;

import com.labs64.netlicensing.gateway.ledger.Change;

/**
 * A system that hears about changes. Each target has a thread of its own, so a slow or broken one delays neither a
 * license nor another target.
 */
public interface ChangeTarget {

    /** How long one delivery may take. When the Gateway stops, it waits no longer than that. */
    Duration TIMEOUT = Duration.ofSeconds(10);

    /** Unique. */
    String name();

    /**
     * Whether the change means anything to the target. Asked when the change is recorded and again before each attempt,
     * so it has to be quick and must not call anyone. An exception counts as yes: then {@link #deliver} has to fail,
     * and says why.
     */
    boolean wants(Change change);

    /**
     * Called again later if it fails, and possibly although it went well: the id of the change tells a repetition. Must
     * send the same each time.
     *
     * @throws DeliveryException if the target did not take the change
     */
    void deliver(Change change) throws DeliveryException;
}
