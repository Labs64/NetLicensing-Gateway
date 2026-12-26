package com.labs64.netlicensing.gateway.inbox;

/** An event that can never be saved, however often it is sent. */
public class UnstorableEventException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    UnstorableEventException(final String message) {
        super(message);
    }
}
