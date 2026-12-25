package com.labs64.netlicensing.gateway.ledger;

import java.util.Map;

/** What a customer bought, as read from the ledger at some moment. */
public record Grant(long id, String source, String number, String customer, String product, String template,
        Map<String, String> properties, int bought, boolean suffixed, int attempts) {

    /** The license number of a unit, from 1. */
    public String license(final int n) {
        return suffixed ? number + "-" + n : number;
    }
}
