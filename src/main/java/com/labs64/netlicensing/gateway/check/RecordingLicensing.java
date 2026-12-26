package com.labs64.netlicensing.gateway.check;

import java.io.PrintStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.CreateResult;
import com.labs64.netlicensing.gateway.licensing.LicenseState;
import com.labs64.netlicensing.gateway.licensing.LicenseeState;
import com.labs64.netlicensing.gateway.licensing.Licensing;

/** Prints what would be written to NetLicensing instead of calling it. */
class RecordingLicensing implements Licensing {

    private final PrintStream out;
    private final Set<String> existing;
    private final Map<String, Map<String, String>> licensees = new HashMap<>();
    private final Map<String, LicenseState> licenses = new HashMap<>();

    RecordingLicensing(final PrintStream out, final Set<String> existing) {
        this.out = out;
        this.existing = new HashSet<>(existing);
    }

    /** An existing license counts as belonging to the licensee that a purchase names. */
    void owned(final String license, final String licensee) {
        if (existing.contains(license)) {
            licenses.putIfAbsent(license, new LicenseState(true, null, licensee, null));
        }
    }

    @Override
    public Optional<LicenseeState> findLicensee(final Account account, final String number) {
        if (existing.contains(number)) {
            licensees.putIfAbsent(number, new HashMap<>());
        }
        return Optional.ofNullable(licensees.get(number)).map(p -> new LicenseeState(Map.copyOf(p)));
    }

    @Override
    public CreateResult createLicensee(final Account account, final String productNumber, final String number,
            final Map<String, String> properties) {
        out.println("  create licensee " + number + (properties.isEmpty() ? "" : " " + properties));
        licensees.put(number, new HashMap<>(properties));
        return CreateResult.CREATED;
    }

    @Override
    public void setLicenseeProperty(final Account account, final String number, final String name,
            final String value) {
        out.println("  set licensee " + number + " " + name + "=" + value);
        licensees.computeIfAbsent(number, key -> new HashMap<>()).put(name, value);
    }

    @Override
    public Optional<LicenseState> findLicense(final Account account, final String number) {
        // as long as no purchase names the licensee of an existing one, it is not known
        return Optional.ofNullable(licenses.get(number)).or(() -> existing.contains(number)
                ? Optional.of(new LicenseState(true, null, null, null))
                : Optional.empty());
    }

    @Override
    public boolean isTimeVolume(final Account account, final String templateNumber) {
        return false;
    }

    @Override
    public CreateResult createLicense(final Account account, final String licenseeNumber,
            final String templateNumber, final String number, final Map<String, String> properties) {
        out.println("  create license " + number + " template=" + templateNumber + " licensee=" + licenseeNumber
                + (properties.isEmpty() ? "" : " " + properties));
        return licenses.putIfAbsent(number, new LicenseState(true, null, licenseeNumber, templateNumber)) == null
                ? CreateResult.CREATED
                : CreateResult.EXISTS;
    }

    @Override
    public void deactivateLicense(final Account account, final String number, final String reason) {
        out.println("  deactivate license " + number);
        final LicenseState license = licenses.get(number);
        licenses.put(number, license == null ? new LicenseState(false, reason, null, null)
                : new LicenseState(false, reason, license.licensee(), license.template()));
    }
}
