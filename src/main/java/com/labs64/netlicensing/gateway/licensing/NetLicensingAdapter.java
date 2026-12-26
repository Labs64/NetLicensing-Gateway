package com.labs64.netlicensing.gateway.licensing;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.domain.entity.License;
import com.labs64.netlicensing.domain.entity.Licensee;
import com.labs64.netlicensing.domain.entity.impl.LicenseImpl;
import com.labs64.netlicensing.domain.entity.impl.LicenseeImpl;
import com.labs64.netlicensing.domain.vo.Context;
import com.labs64.netlicensing.domain.vo.LicenseType;
import com.labs64.netlicensing.domain.vo.SecurityMode;
import com.labs64.netlicensing.exception.NetLicensingException;
import com.labs64.netlicensing.exception.ServiceException;
import com.labs64.netlicensing.schema.context.Info;
import com.labs64.netlicensing.service.LicenseService;
import com.labs64.netlicensing.service.LicenseTemplateService;
import com.labs64.netlicensing.service.LicenseeService;

/** {@link Licensing} on the NetLicensing REST API. */
@Component
public class NetLicensingAdapter implements Licensing {

    private static final String DEACTIVATED_BY = "gwDeactivatedBy";
    private static final String DUPLICATE = "DuplicateEntityException";

    @FunctionalInterface
    private interface Call<T> {
        T run() throws NetLicensingException;
    }

    /** The client library sets no timeout of its own, so each call runs where it can be abandoned. */
    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
    private final Duration timeout;

    public NetLicensingAdapter(@Value("${gateway.netlicensing.timeout:30s}") final Duration timeout) {
        this.timeout = timeout;
    }

    @Override
    public Optional<LicenseeState> findLicensee(final Account account, final String number) {
        return find(() -> new LicenseeState(Map.copyOf(
                LicenseeService.get(context(account), segment(number)).getLicenseeProperties())));
    }

    @Override
    public CreateResult createLicensee(final Account account, final String productNumber, final String number,
            final Map<String, String> properties) {
        final Licensee licensee = new LicenseeImpl();
        licensee.setNumber(number);
        licensee.setActive(true);
        properties.forEach(licensee::addProperty);
        return create(() -> LicenseeService.create(context(account), productNumber, licensee));
    }

    @Override
    public void setLicenseeProperty(final Account account, final String number, final String name,
            final String value) {
        final Licensee changes = new LicenseeImpl();
        changes.addProperty(name, value);
        call(() -> LicenseeService.update(context(account), segment(number), changes));
    }

    @Override
    public Optional<LicenseState> findLicense(final Account account, final String number) {
        return find(() -> {
            final License license = LicenseService.get(context(account), segment(number));
            return new LicenseState(Boolean.TRUE.equals(license.getActive()),
                    license.getLicenseProperties().get(DEACTIVATED_BY),
                    license.getLicensee() == null ? null : license.getLicensee().getNumber(),
                    license.getLicenseTemplate() == null ? null : license.getLicenseTemplate().getNumber());
        });
    }

    @Override
    public boolean isTimeVolume(final Account account, final String templateNumber) {
        return call(() -> LicenseType.TIMEVOLUME
                .equals(LicenseTemplateService.get(context(account), segment(templateNumber)).getLicenseType()));
    }

    @Override
    public CreateResult createLicense(final Account account, final String licenseeNumber,
            final String templateNumber, final String number, final Map<String, String> properties) {
        final License license = new LicenseImpl();
        license.setNumber(number);
        license.setActive(true);
        license.setHidden(null); // left to the license template
        properties.forEach(license::addProperty);
        // the client takes these two through their setters only and drops them as properties
        if (properties.containsKey("name")) {
            license.setName(properties.get("name"));
        }
        if (properties.containsKey("hidden")) {
            license.setHidden(Boolean.valueOf(properties.get("hidden")));
        }
        return create(() -> LicenseService.create(context(account), licenseeNumber, templateNumber, null, license));
    }

    @Override
    public void deactivateLicense(final Account account, final String number, final String reason) {
        final License changes = new LicenseImpl();
        changes.setActive(false);
        changes.setHidden(null); // the client defaults it to false, which would un-hide a hidden license
        if (reason != null) {
            changes.addProperty(DEACTIVATED_BY, reason);
        }
        call(() -> LicenseService.update(context(account), segment(number), null, changes));
    }

    private static Context context(final Account account) {
        return new Context().setBaseUrl(account.baseUrl())
                .setSecurityMode(SecurityMode.APIKEY_IDENTIFICATION)
                .setApiKey(account.apiKey());
    }

    /** The client puts numbers into the URL path as they are, so encode them here. */
    private static String segment(final String number) {
        return URLEncoder.encode(number, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private <T> Optional<T> find(final Call<T> call) {
        try {
            return Optional.of(call(call));
        } catch (final LicensingException e) {
            if (e.isNotFound()) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private <T> CreateResult create(final Call<T> call) {
        try {
            call(call);
            return CreateResult.CREATED;
        } catch (final LicensingException e) {
            if (DUPLICATE.equals(e.errorId())) {
                return CreateResult.EXISTS;
            }
            throw e;
        }
    }

    private <T> T call(final Call<T> call) {
        final Future<T> result = calls.submit(call::run);
        try {
            return result.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final TimeoutException e) {
            result.cancel(true);
            throw new LicensingException(0, "Timeout");
        } catch (final InterruptedException e) {
            result.cancel(true);
            Thread.currentThread().interrupt();
            throw new LicensingException(0, "Interrupted");
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof ServiceException service) {
                throw new LicensingException(service.getStatusCode(), errorId(service));
            }
            throw new LicensingException(0, e.getCause().getClass().getSimpleName());
        }
    }

    private static String errorId(final ServiceException e) {
        if (e.getErrorResponse() == null || e.getErrorResponse().getInfos() == null) {
            return "unknown";
        }
        return e.getErrorResponse().getInfos().getInfo().stream().map(Info::getId).findFirst().orElse("unknown");
    }
}
