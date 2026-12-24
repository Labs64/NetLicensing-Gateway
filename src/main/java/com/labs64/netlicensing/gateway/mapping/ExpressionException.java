package com.labs64.netlicensing.gateway.mapping;

/** An expression that failed on an event. The message names the place only, never the data. */
public class ExpressionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ExpressionException(final String location) {
        super("expression failed at " + location);
    }
}
