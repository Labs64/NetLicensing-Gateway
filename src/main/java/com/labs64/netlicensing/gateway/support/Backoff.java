package com.labs64.netlicensing.gateway.support;

import java.time.Duration;

/** How long to wait after a failed attempt: 1 minute, doubling to at most 1 hour. */
public final class Backoff {

    private static final int LONGEST = 60;

    private Backoff() {
    }

    /** @param attempts how many have failed, from 1 */
    public static Duration delay(final int attempts) {
        return Duration.ofMinutes(attempts > 6 ? LONGEST : 1L << attempts - 1);
    }
}
