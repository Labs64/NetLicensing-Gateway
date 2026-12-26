package com.labs64.netlicensing.gateway.ledger;

import java.util.Map;

/** What an event can record. Recording the same thing twice changes nothing. */
public interface LedgerWriter {

    /** @param alias may be null; properties the customer already has are kept */
    void customer(String source, String productNumber, String number, String alias, Map<String, String> properties);

    void setProperty(String source, String number, String name, String value);

    /**
     * Records the customer's id in another system, in place of an earlier one.
     *
     * @return false if the id already belongs to another customer; then nothing is stored and a problem is recorded
     */
    boolean link(String source, String number, String system, String externalId);

    /** @return whether the key is held by {@code by}: it was free, or already claimed by the same */
    boolean claim(String source, String key, String by);

    void grant(GrantRequest request);

    /** The grant need not exist yet. */
    void revoke(RevocationRequest request);
}
