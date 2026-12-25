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
        final List<LicenseState> licenses = new ArrayList<>();
        Optional<LicenseState> next = find(account, number + "-1");
        final boolean suffixed = next.isPresent();
        while (next.isPresent()) {
            licenses.add(next.get());
            next = licenses.size() < MAX_UNITS ? find(account, number + "-" + (licenses.size() + 1))
                    : Optional.empty();
        }
        if (!suffixed) {
            find(account, number).ifPresent(licenses::add);
        }
        record(lookup, suffixed, licenses);
    }

    private void record(final Lookup lookup, final boolean suffixed, final List<LicenseState> licenses) {
        final String key = GrantSync.problemKey(lookup.source(), lookup.number());
        // problems first, as nobody would do it once the lookup is recorded
        if (licenses.stream().map(LicenseState::licensee).distinct().count() > 1) {
            ledger.report(new Problem(key, "sync", lookup.source(), lookup.number(),
                    "licenses belong to different licensees"), true);
            ledger.lookedUp(lookup);
            return;
        }
        ledger.resolve(key);
        if (licenses.isEmpty()) {
            ledger.lookedUp(lookup);
        } else if (ledger.adopt(lookup, licenses.getFirst().licensee(), suffixed, licenses.stream()
                .map(license -> new FoundUnit(license.active(), license.deactivatedBy())).toList())) {
            LOG.info("source={} number={} licenses taken over: {}", lookup.source(), mask(lookup.number()),
                    licenses.size());
        }
    }

    /** Two systems can use the same order numbers: a license of another grant counts as not found. */
    private Optional<LicenseState> find(final Account account, final String license) {
        return licensing.get().findLicense(account, license).filter(found -> ledger.sourcesWithLicense(license)
                .stream().noneMatch(source -> mayUse(account, source)));
    }

    private boolean mayUse(final Account account, final String source) {
        try {
            return accounts.of(source).equals(account);
        } catch (final IllegalStateException e) {
            // no longer configured, so nobody knows which account it had
            return true;
        }
    }
}
