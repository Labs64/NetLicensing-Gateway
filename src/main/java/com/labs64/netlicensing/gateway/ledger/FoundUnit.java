package com.labs64.netlicensing.gateway.ledger;

/**
 * A license as NetLicensing has it.
 *
 * @param reason why it was deactivated; null if it was not, or nobody said
 */
public record FoundUnit(boolean active, String reason) {
}
