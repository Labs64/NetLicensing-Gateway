package com.labs64.netlicensing.gateway.licensing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Supplier;

/** NetLicensing as far as the Gateway can tell. Can be called by several threads. */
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
    public final List<String> timeVolumeTemplates = new ArrayList<>();
    public Runnable beforeDeactivate = () -> {
    };

    /** Every call fails. */
    public boolean offline;
    /** Calls fail after this many. */
    public int failAfter = Integer.MAX_VALUE;
    /** The calls that fail because of {@link #failAfter} take effect all the same. */
    public boolean answersLost;
    /** How many calls were made, failed ones included. */
    public int calls;

    public synchronized TreeSet<String> activeLicenses() {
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
        return call(() -> Optional.ofNullable(licensees.get(number)).map(p -> new LicenseeState(Map.copyOf(p))));
    }

    @Override
    public CreateResult createLicensee(final Account account, final String productNumber, final String number,
            final Map<String, String> properties) {
        return call(() -> {
            final String alias = properties.get("aliases");
            if (licensees.containsKey(number)
                    || (alias != null && licensees.values().stream().anyMatch(p -> alias.equals(p.get("aliases"))))) {
                return CreateResult.EXISTS;
            }
            licensees.put(number, new LinkedHashMap<>(properties));
            return CreateResult.CREATED;
        });
    }

    @Override
    public void setLicenseeProperty(final Account account, final String number, final String name,
            final String value) {
        call(() -> existing(licensees, number).put(name, value));
    }

    @Override
    public Optional<LicenseState> findLicense(final Account account, final String number) {
        return call(() -> Optional.ofNullable(licenses.get(number))
                .map(l -> new LicenseState(l.active, l.deactivatedBy, l.licensee, l.template)));
    }

    @Override
    public boolean isTimeVolume(final Account account, final String templateNumber) {
        return call(() -> timeVolumeTemplates.contains(templateNumber));
    }

    @Override
    public CreateResult createLicense(final Account account, final String licenseeNumber,
            final String templateNumber, final String number, final Map<String, String> properties) {
        return call(() -> {
            existing(licensees, licenseeNumber);
            return licenses.putIfAbsent(number, new Stored(licenseeNumber, templateNumber, properties)) == null
                    ? CreateResult.CREATED
                    : CreateResult.EXISTS;
        });
    }

    @Override
    public void deactivateLicense(final Account account, final String number, final String reason) {
        beforeDeactivate.run();
        call(() -> {
            final Stored license = existing(licenses, number);
            license.active = false;
            license.deactivatedBy = reason;
            return license;
        });
    }

    private synchronized <T> T call(final Supplier<T> call) {
        calls++;
        if (offline || calls > failAfter) {
            if (!offline && answersLost) {
                call.get();
            }
            throw new LicensingException(0, "Timeout");
        }
        return call.get();
    }

    private static <T> T existing(final Map<String, T> entities, final String number) {
        final T entity = entities.get(number);
        if (entity == null) {
            throw new LicensingException(400, "NotFoundException");
        }
        return entity;
    }
}
