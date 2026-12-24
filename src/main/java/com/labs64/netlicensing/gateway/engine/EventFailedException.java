package com.labs64.netlicensing.gateway.engine;

/** An event that could not be applied. The reason is safe to log: it never holds request data. */
public class EventFailedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public EventFailedException(final String safeReason) {
        super(safeReason);
    }
}
