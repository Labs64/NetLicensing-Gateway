package com.labs64.netlicensing.gateway.ledger;

/**
 * The licenses of a revoked purchase that the ledger does not know. NetLicensing may have them.
 *
 * @param number that of the grant
 * @param attempts how many lookups have failed
 */
public record Lookup(String source, String number, int attempts) {
}
