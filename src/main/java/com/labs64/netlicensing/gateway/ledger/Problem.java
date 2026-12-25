package com.labs64.netlicensing.gateway.ledger;

/**
 * Something an operator has to look at.
 *
 * @param key the same for every report of the same problem
 * @param reason a code or a short text without buyer data; other systems get to see it
 */
public record Problem(String key, String kind, String source, String reference, String reason) {
}
