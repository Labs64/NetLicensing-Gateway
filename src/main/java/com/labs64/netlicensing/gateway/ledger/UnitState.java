package com.labs64.netlicensing.gateway.ledger;

/**
 * A unit that was never created has no state. One that is DEACTIVATING may already be inactive in NetLicensing, so its
 * deactivation is finished whatever is owed by then.
 */
public enum UnitState { ACTIVE, DEACTIVATING, INACTIVE }
