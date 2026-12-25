package com.labs64.netlicensing.gateway.out;

/** A target did not take a change. The message is a reason code that is logged and stored, never content. */
public class DeliveryException extends Exception {

    private static final long serialVersionUID = 1L;

    public DeliveryException(final String reason) {
        super(reason);
    }
}
