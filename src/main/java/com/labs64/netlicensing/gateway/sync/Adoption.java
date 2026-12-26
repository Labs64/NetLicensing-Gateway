package com.labs64.netlicensing.gateway.sync;

import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.labs64.netlicensing.gateway.config.Accounts;
import com.labs64.netlicensing.gateway.ledger.FoundUnit;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Lookup;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.LicenseState;
import com.labs64.netlicensing.gateway.licensing.Licensing;

/** Takes over licenses that NetLicensing has and the ledger does not know: 3.0 created them, or the ledger was lost. */
class Adoption {

    private static final Logger LOG = LoggerFactory.getLogger(Adoption.class);
    private static final int MAX_UNITS = 1000;
    private static final String NOT_CERTAIN = "owner of the license is not certain";

    private final Ledger ledger;
    private final Supplier<Licensing> licensing;
    private final Accounts accounts;

    /** @param licensing asked before each call */
    Adoption(final Ledger ledger, final Supplier<Licensing> licensing, final Accounts accounts) {
        this.ledger = ledger;
        this.licensing = licensing;
        this.accounts = accounts;
    }

    /** Nothing is recorded before the lookup is complete. */
    void lookUp(final Account account, final Lookup lookup) {
        final String number = lookup.number();
        Optional<LicenseState> next = find(account, lookup, number + "-1");
        final boolean suffixed = next.isPresent();
        final Optional<LicenseState> single = find(account, lookup, number);
        if (suffixed && single.isPresent()) {
            // without quantities, both are orders of their own
            leave(lookup, NOT_CERTAIN);
            return;
        }
        final List<LicenseState> licenses = new ArrayList<>(single.stream().toList());
        while (next.isPresent()) {
            licenses.add(next.get());
            next = licenses.size() < MAX_UNITS ? find(account, lookup, number + "-" + (licenses.size() + 1))
                    : Optional.empty();
        }
        record(lookup, suffixed, licenses);
    }

    private void record(final Lookup lookup, final boolean suffixed, final List<LicenseState> licenses) {
        if (licenses.stream().map(LicenseState::licensee).distinct().count() > 1) {
            leave(lookup, "licenses belong to different licensees");
            return;
        }
        if (!licenses.isEmpty() && !isOwner(lookup, licenses)) {
            leave(lookup, NOT_CERTAIN);
            return;
        }
        // first, as nobody would do it once the lookup is recorded
        ledger.resolve(GrantSync.problemKey(lookup.source(), lookup.number()));
        if (licenses.isEmpty()) {
            ledger.lookedUp(lookup);
        } else if (ledger.adopt(lookup, licenses.getFirst().licensee(), suffixed, licenses.stream()
                .map(license -> new FoundUnit(license.active(), license.deactivatedBy())).toList())) {
            LOG.info("source={} number={} licenses taken over: {}", lookup.source(), mask(lookup.number()),
                    licenses.size());
        }
    }

    /** Takes nothing over; an operator has to decide. */
    private void leave(final Lookup lookup, final String reason) {
        // first, as nobody would do it once the lookup is recorded
        ledger.reportAnew(new Problem(GrantSync.problemKey(lookup.source(), lookup.number()), "sync", lookup.source(),
                lookup.number(), reason), true);
        ledger.lookedUp(lookup);
    }

    /** Two systems can use the same order numbers. Then only the template can tell whose licenses these are. */
    private boolean isOwner(final Lookup lookup, final List<LicenseState> licenses) {
        if (accounts.isAlone(lookup.source())) {
            return true;
        }
        final Optional<String> template = lookup.product() == null ? Optional.empty()
                : accounts.template(lookup.source(), lookup.product());
        return template.isPresent()
                && licenses.stream().allMatch(license -> template.get().equals(license.template()));
    }

    /** A license that belongs to another grant counts as not found. */
    private Optional<LicenseState> find(final Account account, final Lookup lookup, final String license) {
        return licensing.get().findLicense(account, license).filter(found -> ledger.sourcesWithLicense(license)
                .stream().noneMatch(source -> accounts.mayShareLicenses(lookup.source(), source)));
    }
}
