package com.labs64.netlicensing.gateway.licensing;

import java.util.Map;
import java.util.Optional;

/** The operations on the NetLicensing entity model that mappings can use. */
public interface Licensing {

    Optional<LicenseeState> findLicensee(Account account, String number);

    CreateResult createLicensee(Account account, String productNumber, String number, Map<String, String> properties);

    void setLicenseeProperty(Account account, String number, String name, String value);

    Optional<LicenseState> findLicense(Account account, String number);

    boolean isTimeVolume(Account account, String templateNumber);

    CreateResult createLicense(Account account, String licenseeNumber, String templateNumber, String number,
            Map<String, String> properties);

    /** @param reason stored with the license, may be null */
    void deactivateLicense(Account account, String number, String reason);
}
