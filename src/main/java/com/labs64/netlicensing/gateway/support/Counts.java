package com.labs64.netlicensing.gateway.support;

/** How much of something waits, has failed, and is done with. */
public record Counts(int waiting, int failed, int done) {

    public Counts plus(final Counts other) {
        return new Counts(waiting + other.waiting, failed + other.failed, done + other.done);
    }
}
