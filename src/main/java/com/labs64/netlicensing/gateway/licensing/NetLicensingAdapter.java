package com.labs64.netlicensing.gateway.licensing;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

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
    private static final String NOT_FOUND = "NotFoundException";
    private static final String DUPLICATE = "DuplicateEntityException";

    @FunctionalInterface
    private interface Call<T> {
        T run() throws NetLicensingException;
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
                    license.getLicenseProperties().get(DEACTIVATED_BY));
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
        properties.forEach(license::addProperty);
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

    private static <T> Optional<T> find(final Call<T> call) {
        try {
            return Optional.of(call(call));
        } catch (final LicensingException e) {
            if (NOT_FOUND.equals(e.errorId())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private static <T> CreateResult create(final Call<T> call) {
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

    private static <T> T call(final Call<T> call) {
        try {
            return call.run();
        } catch (final ServiceException e) {
            throw new LicensingException(e.getStatusCode(), errorId(e));
        } catch (final NetLicensingException | RuntimeException e) {
            throw new LicensingException(0, e.getClass().getSimpleName());
        }
    }

    private static String errorId(final ServiceException e) {
        if (e.getErrorResponse() == null || e.getErrorResponse().getInfos() == null) {
            return "unknown";
        }
        return e.getErrorResponse().getInfos().getInfo().stream().map(Info::getId).findFirst().orElse("unknown");
    }
}
