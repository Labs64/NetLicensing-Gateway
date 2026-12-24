package com.labs64.netlicensing.gateway.mapping;

/** A mapping file that cannot be used. Stops startup. */
public class MappingException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public MappingException(final String message) {
        super(message);
    }
}
