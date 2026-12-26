package com.labs64.netlicensing.gateway.ledger;

import java.util.Map;

/**
 * A customer as read from the ledger at some moment.
 *
 * @param productNumber null if no event named the customer yet, only a property of it
 * @param alias an e-mail address in most cases; null once the licensee exists
 * @param properties for a new licensee; an existing one gets those it does not have
 * @param setProperties replace what the licensee has
 * @param synced whether NetLicensing has the properties
 */
public record Customer(String source, String number, String productNumber, String alias,
        Map<String, String> properties, Map<String, String> setProperties, boolean licenseeExists, boolean synced,
        int attempts) {

    /** Without buyer data. */
    @Override
    public String toString() {
        return "Customer[licenseeExists=" + licenseeExists + ", synced=" + synced + "]";
    }
}
