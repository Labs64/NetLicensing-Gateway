package com.labs64.netlicensing.gateway.licensing;

/** @param licensee the number of the licensee that has the license */
public record LicenseState(boolean active, String deactivatedBy, String licensee) {
}
