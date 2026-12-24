package com.labs64.netlicensing.gateway.engine;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.CreateResult;
import com.labs64.netlicensing.gateway.licensing.LicenseState;
import com.labs64.netlicensing.gateway.licensing.LicenseeState;
import com.labs64.netlicensing.gateway.licensing.Licensing;

/** NetLicensing as far as the engine can tell. */
public class InMemoryLicensing implements Licensing {

    public static final class Stored {
        public final String licensee;
        public final String template;
        public final Map<String, String> properties;
        public boolean active = true;
        public String deactivatedBy;

        Stored(final String licensee, final String template, final Map<String, String> properties) {
            this.licensee = licensee;
            this.template = template;
            this.properties = properties;
        }
    }

    public final Map<String, Map<String, String>> licensees = new LinkedHashMap<>();
    public final Map<String, Stored> licenses = new LinkedHashMap<>();
    public final List<String> timeVolumeTemplates = new java.util.ArrayList<>();
    public Runnable beforeDeactivate = () -> {
    };

    public TreeSet<String> activeLicenses() {
        final TreeSet<String> numbers = new TreeSet<>();
        licenses.forEach((number, license) -> {
            if (license.active) {
                numbers.add(number);
            }
        });
        return numbers;
    }

    @Override
    public Optional<LicenseeState> findLicensee(final Account account, final String number) {
        return Optional.ofNullable(licensees.get(number)).map(p -> new LicenseeState(Map.copyOf(p)));
    }

    @Override
    public CreateResult createLicensee(final Account account, final String productNumber, final String number,
            final Map<String, String> properties) {
        final String alias = properties.get("aliases");
        if (licensees.containsKey(number)
                || (alias != null && licensees.values().stream().anyMatch(p -> alias.equals(p.get("aliases"))))) {
            return CreateResult.EXISTS;
        }
        licensees.put(number, new LinkedHashMap<>(properties));
        return CreateResult.CREATED;
    }

    @Override
    public void setLicenseeProperty(final Account account, final String number, final String name,
            final String value) {
        licensees.get(number).put(name, value);
    }

    @Override
    public Optional<LicenseState> findLicense(final Account account, final String number) {
        return Optional.ofNullable(licenses.get(number)).map(l -> new LicenseState(l.active, l.deactivatedBy));
    }

    @Override
    public boolean isTimeVolume(final Account account, final String templateNumber) {
        return timeVolumeTemplates.contains(templateNumber);
    }

    @Override
    public CreateResult createLicense(final Account account, final String licenseeNumber,
            final String templateNumber, final String number, final Map<String, String> properties) {
        return licenses.putIfAbsent(number, new Stored(licenseeNumber, templateNumber, properties)) == null
                ? CreateResult.CREATED
                : CreateResult.EXISTS;
    }

    @Override
    public void deactivateLicense(final Account account, final String number, final String reason) {
        beforeDeactivate.run();
        licenses.get(number).active = false;
        licenses.get(number).deactivatedBy = reason;
    }
}
