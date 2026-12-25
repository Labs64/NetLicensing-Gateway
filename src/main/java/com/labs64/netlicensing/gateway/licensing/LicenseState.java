package com.labs64.netlicensing.gateway.licensing;

/**
 * @param licensee the number of the licensee that has the license
 * @param template the number of the license template it was created from
 */
public record LicenseState(boolean active, String deactivatedBy, String licensee, String template) {
}
