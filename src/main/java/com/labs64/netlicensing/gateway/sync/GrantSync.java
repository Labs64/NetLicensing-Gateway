package com.labs64.netlicensing.gateway.sync;

import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.config.Accounts;
import com.labs64.netlicensing.gateway.ledger.Customer;
import com.labs64.netlicensing.gateway.ledger.Grant;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Lookup;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.ledger.UnitState;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.CreateResult;
import com.labs64.netlicensing.gateway.licensing.LicenseState;
import com.labs64.netlicensing.gateway.licensing.Licensing;
import com.labs64.netlicensing.gateway.licensing.LicensingException;
import com.labs64.netlicensing.gateway.support.Backoff;

/**
 * Makes NetLicensing match the ledger, one grant at a time. What a call did is recorded at once, so a stop at any point
 * is made up for by the next sync. No transaction is open during a call.
 */
@Component
public class GrantSync {

    private static final Logger LOG = LoggerFactory.getLogger(GrantSync.class);
    private static final int FAILURES_NEEDING_ATTENTION = 5;
    /** How many licenses to create or deactivate before others get their turn. */
    private static final int LICENSES_AT_ONCE = 25;
    /** Much longer than NetLicensing may go on with a call that got no answer. */
    private static final Duration CREATING = Duration.ofHours(1);

    /** Takes an exception of the hook past everything that would count it as a failed sync. */
    private static final class HookFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;
        private final RuntimeException reason;

        HookFailedException(final RuntimeException reason) {
            super(reason);
            this.reason = reason;
        }
    }

    private final Ledger ledger;
    private final Licensing licensing;
    private final Accounts accounts;
    private final LicenseeSync licensees;
    private final Adoption adoption;
    private Runnable beforeCall = () -> {
    };

    public GrantSync(final Ledger ledger, final Licensing licensing, final Accounts accounts) {
        this.ledger = ledger;
        this.licensing = licensing;
        this.accounts = accounts;
        this.licensees = new LicenseeSync(ledger, this::netLicensing);
        this.adoption = new Adoption(ledger, this::netLicensing, accounts);
    }

    /**
     * @param hook runs right before each call to NetLicensing. With an exception it ends the sync: no failure is
     *             recorded, the rest stays due, and the exception reaches the caller unless a database lock was in the
     *             way
     */
    public void beforeEachCall(final Runnable hook) {
        this.beforeCall = hook;
    }

    private Licensing netLicensing() {
        try {
            beforeCall.run();
        } catch (final PessimisticLockingFailureException e) {
            throw e;
        } catch (final RuntimeException e) {
            throw new HookFailedException(e);
        }
        return licensing;
    }

    /**
     * Syncs the next grant that is due or, if there is none, the next customer. A failure is recorded and the same is
     * due again later. A large grant is synced in parts, so that others need not wait for all of it.
     *
     * @return false if nothing is due, or if a database lock was in the way: then the same is still due, and the caller
     *         should pause before the next try
     */
    public boolean syncNext(final Instant now) {
        final List<Grant> grants = ledger.dueGrants(now, 1);
        if (!grants.isEmpty()) {
            return syncGrant(grants.getFirst(), now);
        }
        final List<Customer> customers = ledger.dueCustomers(now, 1);
        if (!customers.isEmpty()) {
            return syncCustomer(customers.getFirst(), now);
        }
        return false;
    }

    /**
     * Looks up the licenses of the next revocation whose purchase the ledger does not know, and takes over what it
     * finds; the next sync then carries out the revocation. A failure is recorded and the same is due again later.
     *
     * @return as for {@link #syncNext}
     */
    public boolean adoptNext(final Instant now) {
        final Optional<Lookup> next = ledger.nextLookup(now);
        if (next.isEmpty()) {
            return false;
        }
        final Lookup lookup = next.get();
        return attempt(lookup.source(), lookup.number(), () -> adoption.lookUp(account(lookup.source()), lookup),
                reason -> {
                    final int attempts = lookup.attempts() + 1;
                    ledger.lookupFailed(lookup, now.plus(Backoff.delay(attempts)));
                    reportIfRepeated(attempts, new Problem(problemKey(lookup.source(), lookup.number()), "sync",
                            lookup.source(), lookup.number(), reason));
                });
    }

    /** The same for a lookup, so that the sync of the grant settles what the lookup could not. */
    static String problemKey(final String source, final String number) {
        return "sync:" + source + ":" + number;
    }

    private boolean syncGrant(final Grant grant, final Instant now) {
        final String key = problemKey(grant.source(), grant.number());
        return attempt(grant.source(), grant.number(), () -> {
            if (!bringInLine(grant, now)) {
                ledger.syncPaused(grant, now);
                return;
            }
            // first, as nobody would do it once the grant is no longer due
            ledger.resolve(key);
            ledger.synced(grant, now);
        }, reason -> {
            final int attempts = grant.attempts() + 1;
            ledger.syncFailed(grant, reason, now.plus(Backoff.delay(attempts)));
            reportIfRepeated(attempts, new Problem(key, "sync", grant.source(), grant.number(), reason));
        });
    }

    private boolean syncCustomer(final Customer customer, final Instant now) {
        return attempt(customer.source(), customer.number(), () -> licensees.sync(account(customer.source()), customer),
                reason -> {
                    final int attempts = customer.attempts() + 1;
                    ledger.customerFailed(customer, reason, now.plus(Backoff.delay(attempts)));
                    reportIfRepeated(attempts, new Problem(LicenseeSync.problemKey(customer), "sync",
                            customer.source(), customer.number(), reason));
                });
    }

    /**
     * @param failed gets a reason code
     * @return false if a database lock was in the way
     */
    private static boolean attempt(final String source, final String number, final Runnable work,
            final Consumer<String> failed) {
        try {
            final String reason = failureOf(work);
            if (reason != null) {
                LOG.warn("source={} number={} sync failed: {}", source, mask(number), reason);
                failed.accept(reason);
            }
            return true;
        } catch (final PessimisticLockingFailureException e) {
            // another transaction was in the way; nothing is recorded, so it is still due
            LOG.warn("source={} number={} sync interrupted by a database lock", source, mask(number));
            return false;
        } catch (final HookFailedException e) {
            throw e.reason;
        }
    }

    private static String failureOf(final Runnable work) {
        try {
            work.run();
            return null;
        } catch (final PessimisticLockingFailureException | HookFailedException e) {
            throw e;
        } catch (final SyncFailedException e) {
            return e.getMessage();
        } catch (final LicensingException e) {
            return e.status() == 0 ? e.errorId() : e.status() + " " + e.errorId();
        } catch (final RuntimeException e) {
            // the message may hold anything
            return e.getClass().getSimpleName();
        }
    }

    private void reportIfRepeated(final int attempts, final Problem problem) {
        if (attempts >= FAILURES_NEEDING_ATTENTION) {
            ledger.report(problem, true);
        }
    }

    /**
     * What is to be taken away comes first, so that a problem with the licensee cannot keep a refunded license active.
     * One action at a time, as events may change what is owed during a call.
     *
     * @return false if there is more to do than at once
     */
    private boolean bringInLine(final Grant grant, final Instant now) {
        final Account account = account(grant.source());
        Map<String, String> properties = null;
        int licenses = 0;
        while (true) {
            final List<SyncPlan.Action> plan = plan(grant);
            if (plan.isEmpty()) {
                if (foundUnrecorded(account, grant)) {
                    continue;
                }
                break;
            }
            if (licenses++ == LICENSES_AT_ONCE) {
                return false;
            }
            switch (plan.getFirst()) {
                case SyncPlan.Action.Create create -> {
                    if (properties == null) {
                        // also if it was synced: a licensee deleted in NetLicensing is created again
                        customer(grant).ifPresent(customer -> licensees.sync(account, customer));
                        properties = licenseProperties(account, grant);
                    }
                    create(account, grant, create.n(), properties, now);
                }
                case SyncPlan.Action.Deactivate deactivate -> deactivate(account, grant, deactivate.n());
            }
        }
        customer(grant).filter(customer -> !customer.synced())
                .ifPresent(customer -> licensees.sync(account, customer));
        return true;
    }

    private Optional<Customer> customer(final Grant grant) {
        return ledger.findCustomer(grant.source(), grant.customer());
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

    // licenses

    private Map<String, String> licenseProperties(final Account account, final Grant grant) {
        final Map<String, String> properties = new LinkedHashMap<>(grant.properties());
        if (netLicensing().isTimeVolume(account, grant.template())) {
            properties.putIfAbsent("startDate", "now");
        }
        return properties;
    }

    private void create(final Account account, final Grant grant, final int n, final Map<String, String> properties,
            final Instant now) {
        final String number = grant.license(n);
        final Licensing connected = netLicensing();
        ledger.unitCreating(grant, now.plus(CREATING));
        final CreateResult result = connected.createLicense(account, grant.customer(), grant.template(), number,
                new LinkedHashMap<>(properties));
        if (result == CreateResult.CREATED) {
            ledger.unitCreated(grant, n);
        } else {
            recordFound(grant, n, netLicensing().findLicense(account, number)
                    .orElseThrow(() -> new SyncFailedException("license exists but was not found")));
        }
        done(grant.source(), "license.create", number, result.name());
    }

    private void deactivate(final Account account, final Grant grant, final int n) {
        final String number = grant.license(n);
        final String reason = ledger.unitDeactivating(grant, n);
        String outcome = "deactivated";
        try {
            netLicensing().deactivateLicense(account, number, reason.isEmpty() ? null : reason);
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
     * no longer part of the plan and would stay active. The same if NetLicensing creates it after the call was given
     * up; then a later sync finds it, see {@link Ledger#unitCreating}. Units are created from the lowest number, so it
     * can only be the first one not recorded.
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
        final Optional<LicenseState> license = netLicensing().findLicense(account, grant.license(n));
        if (license.isEmpty()) {
            return false;
        }
        recordFound(grant, n, license.get());
        return true;
    }

    private void recordFound(final Grant grant, final int n, final LicenseState license) {
        // two sources can come up with the same number; a grant without a customer takes what it finds
        if (grant.customer() != null && !grant.customer().equals(license.licensee())) {
            throw new SyncFailedException("license belongs to another licensee");
        }
        if (license.active()) {
            ledger.unitCreated(grant, n);
        } else {
            ledger.unitFoundInactive(grant, n, license.deactivatedBy());
        }
    }

    private static void done(final String source, final String operation, final String number, final String outcome) {
        LOG.info("source={} {} number={} outcome={}", source, operation, mask(number), outcome);
    }
}
