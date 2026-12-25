package com.labs64.netlicensing.gateway.sync;

import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.config.Accounts;
import com.labs64.netlicensing.gateway.ledger.Customer;
import com.labs64.netlicensing.gateway.ledger.Grant;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.ledger.UnitState;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.CreateResult;
import com.labs64.netlicensing.gateway.licensing.LicenseState;
import com.labs64.netlicensing.gateway.licensing.LicenseeState;
import com.labs64.netlicensing.gateway.licensing.Licensing;
import com.labs64.netlicensing.gateway.licensing.LicensingException;
import com.labs64.netlicensing.gateway.support.Backoff;

import tools.jackson.databind.json.JsonMapper;

/**
 * Makes NetLicensing match the ledger, one grant at a time. What a call did is recorded at once, so a stop at any point
 * is made up for by the next sync. No transaction is open during a call.
 */
@Component
public class GrantSync {

    private static final Logger LOG = LoggerFactory.getLogger(GrantSync.class);
    private static final int FAILURES_NEEDING_ATTENTION = 5;

    private final JsonMapper json = JsonMapper.builder().build();
    private final Ledger ledger;
    private final Licensing licensing;
    private final Accounts accounts;

    public GrantSync(final Ledger ledger, final Licensing licensing, final Accounts accounts) {
        this.ledger = ledger;
        this.licensing = licensing;
        this.accounts = accounts;
    }

    /**
     * Syncs the oldest grant that is due. A failure is recorded and the grant is due again later.
     *
     * @return false if no grant is due
     */
    public boolean syncNext(final Instant now) {
        final List<Grant> due = ledger.dueGrants(now, 1);
        if (due.isEmpty()) {
            return false;
        }
        final Grant grant = due.getFirst();
        try {
            sync(grant, now);
        } catch (final PessimisticLockingFailureException e) {
            // another transaction was in the way; the grant is still due
            LOG.warn("source={} grant={} sync interrupted by a database lock", grant.source(), mask(grant.number()));
        }
        return true;
    }

    private void sync(final Grant grant, final Instant now) {
        try {
            bringInLine(grant);
            // first, as nobody would do it once the grant is no longer due
            ledger.resolve(problemKey(grant));
            ledger.synced(grant);
        } catch (final PessimisticLockingFailureException e) {
            throw e;
        } catch (final SyncFailedException e) {
            failed(grant, e.getMessage(), now);
        } catch (final LicensingException e) {
            failed(grant, e.status() == 0 ? e.errorId() : e.status() + " " + e.errorId(), now);
        } catch (final RuntimeException e) {
            // the message may hold anything
            failed(grant, e.getClass().getSimpleName(), now);
        }
    }

    private void failed(final Grant grant, final String reason, final Instant now) {
        final int attempts = grant.attempts() + 1;
        LOG.warn("source={} grant={} sync failed: {} attempts={}", grant.source(), mask(grant.number()), reason,
                attempts);
        ledger.syncFailed(grant, reason, now.plus(Backoff.delay(attempts)));
        if (attempts >= FAILURES_NEEDING_ATTENTION) {
            ledger.report(new Problem(problemKey(grant), "sync", grant.source(), grant.number(), reason), true);
        }
    }

    private static String problemKey(final Grant grant) {
        return "sync:" + grant.source() + ":" + grant.number();
    }

    private void bringInLine(final Grant grant) {
        final Account account = account(grant.source());
        final Customer customer = ledger.findCustomer(grant.source(), grant.customer()).orElse(null);
        // a licensee deleted in NetLicensing is created again for a new license, but not to take one away
        if (customer != null && (!customer.synced()
                || plan(grant).stream().anyMatch(action -> action instanceof SyncPlan.Action.Create))) {
            syncLicensee(account, customer);
        }
        Map<String, String> properties = null;
        while (true) {
            final List<SyncPlan.Action> plan = plan(grant);
            if (plan.isEmpty()) {
                if (!foundUnrecorded(account, grant)) {
                    return;
                }
                continue;
            }
            // one at a time, as events may change what is owed during a call
            switch (plan.getFirst()) {
                case SyncPlan.Action.Create create -> {
                    if (properties == null) {
                        properties = licenseProperties(account, grant);
                    }
                    create(account, grant, create.n(), properties);
                }
                case SyncPlan.Action.Deactivate deactivate -> deactivate(account, grant, deactivate.n());
            }
        }
    }

    private Account account(final String source) {
        try {
            return accounts.of(source);
        } catch (final IllegalStateException e) {
            throw new SyncFailedException("source not configured");
        }
    }

    private List<SyncPlan.Action> plan(final Grant grant) {
        return SyncPlan.of(grant.bought(), ledger.owed(grant), ledger.units(grant));
    }

    // licensees

    private void syncLicensee(final Account account, final Customer customer) {
        final Optional<LicenseeState> found = licensing.findLicensee(account, customer.number());
        final LicenseeState licensee = found.isPresent() ? found.get() : createLicensee(account, customer);
        if (licensee != null) {
            if (!customer.licenseeExists()) {
                ledger.licenseeExists(customer);
            }
            if (customer.synced()) {
                return;
            }
            updateLicensee(account, customer, licensee);
        }
        ledger.customerSynced(customer);
    }

    /** @return null if the licensee was created with all properties, otherwise the one that exists by now */
    private LicenseeState createLicensee(final Account account, final Customer customer) {
        if (customer.productNumber() == null) {
            throw new SyncFailedException("licensee not found");
        }
        final Map<String, String> properties = new LinkedHashMap<>(customer.properties());
        if (customer.alias() != null && !customer.alias().isBlank()) {
            properties.put("aliases", json.writeValueAsString(List.of(customer.alias())));
        }
        properties.putAll(customer.setProperties());
        final CreateResult result = licensing.createLicensee(account, customer.productNumber(), customer.number(),
                properties);
        if (result == CreateResult.EXISTS) {
            return licensing.findLicensee(account, customer.number())
                    .orElseThrow(() -> new SyncFailedException("alias already belongs to another licensee"));
        }
        ledger.licenseeExists(customer);
        done(customer.source(), "licensee.ensure", customer.number(), result.name());
        return null;
    }

    private void updateLicensee(final Account account, final Customer customer, final LicenseeState licensee) {
        final Map<String, String> changes = new LinkedHashMap<>(customer.properties());
        changes.keySet().removeAll(licensee.properties().keySet());
        changes.putAll(customer.setProperties());
        changes.forEach((name, value) -> {
            licensing.setLicenseeProperty(account, customer.number(), name, value);
            done(customer.source(), "licensee.setProperty", customer.number(), "updated");
        });
    }

    // licenses

    private Map<String, String> licenseProperties(final Account account, final Grant grant) {
        final Map<String, String> properties = new LinkedHashMap<>(grant.properties());
        if (licensing.isTimeVolume(account, grant.template())) {
            properties.put("startDate", "now");
        }
        return properties;
    }

    private void create(final Account account, final Grant grant, final int n, final Map<String, String> properties) {
        final String number = grant.license(n);
        final CreateResult result = licensing.createLicense(account, grant.customer(), grant.template(), number,
                new LinkedHashMap<>(properties));
        if (result == CreateResult.CREATED) {
            ledger.unitCreated(grant, n);
        } else {
            recordFound(grant, n, licensing.findLicense(account, number)
                    .orElseThrow(() -> new SyncFailedException("license exists but was not found")));
        }
        done(grant.source(), "license.create", number, result.name());
    }

    private void deactivate(final Account account, final Grant grant, final int n) {
        final String number = grant.license(n);
        final String reason = ledger.reasonFor(grant);
        String outcome = "deactivated";
        try {
            licensing.deactivateLicense(account, number, reason.isEmpty() ? null : reason);
        } catch (final LicensingException e) {
            if (!e.isNotFound()) {
                throw e;
            }
            outcome = "missing";
        }
        ledger.unitDeactivated(grant, n, reason);
        done(grant.source(), "license.deactivate", number, outcome);
    }

    /**
     * If the last sync stopped between creating a license and recording it, and a refund came in since, that license is
     * no longer part of the plan and would stay active. Units are created from the lowest number, so it can only be the
     * first one not recorded.
     */
    private boolean foundUnrecorded(final Account account, final Grant grant) {
        final Map<Integer, UnitState> units = ledger.units(grant);
        int n = 1;
        while (units.containsKey(n)) {
            n++;
        }
        if (n > grant.bought()) {
            return false;
        }
        final Optional<LicenseState> license = licensing.findLicense(account, grant.license(n));
        if (license.isEmpty()) {
            return false;
        }
        recordFound(grant, n, license.get());
        return true;
    }

    private void recordFound(final Grant grant, final int n, final LicenseState license) {
        if (license.active()) {
            ledger.unitCreated(grant, n);
        } else {
            ledger.unitFoundInactive(grant, n, license.deactivatedBy());
        }
    }

    private static void done(final String source, final String operation, final String number, final String outcome) {
        LOG.info("source={} {} number={} outcome={}", source, operation, mask(number), outcome);
    }

    /** Its message is one of the fixed reasons in this class. */
    private static final class SyncFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        SyncFailedException(final String reason) {
            super(reason);
        }
    }
}
