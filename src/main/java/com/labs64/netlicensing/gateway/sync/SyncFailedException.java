package com.labs64.netlicensing.gateway.sync;

/** Its message is a fixed reason, which operators and other systems get to see: never a value from an event. */
class SyncFailedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    SyncFailedException(final String reason) {
        super(reason);
    }
}
