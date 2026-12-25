package com.labs64.netlicensing.gateway.sync;

import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.labs64.netlicensing.gateway.ledger.Customer;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.CreateResult;
import com.labs64.netlicensing.gateway.licensing.LicenseeState;
import com.labs64.netlicensing.gateway.licensing.Licensing;

import tools.jackson.databind.json.JsonMapper;

/** Creates the licensee of a customer if it is missing, and gives it the properties. */
class LicenseeSync {

    private static final Logger LOG = LoggerFactory.getLogger(LicenseeSync.class);

    private final JsonMapper json = JsonMapper.builder().build();
    private final Ledger ledger;
    private final Supplier<Licensing> licensing;

    /** @param licensing asked before each call */
    LicenseeSync(final Ledger ledger, final Supplier<Licensing> licensing) {
        this.ledger = ledger;
        this.licensing = licensing;
    }

    static String problemKey(final Customer customer) {
        return "customer:" + customer.source() + ":" + customer.number();
    }

    void sync(final Account account, final Customer customer) {
        final Optional<LicenseeState> found = licensing.get().findLicensee(account, customer.number());
        final LicenseeState licensee = found.isPresent() ? found.get() : create(account, customer);
        if (licensee != null) {
            if (!customer.licenseeExists()) {
                ledger.licenseeExists(customer);
            }
            if (customer.synced()) {
                return;
            }
            update(account, customer, licensee);
        }
        // first, as nobody would do it once the customer is synced
        ledger.resolve(problemKey(customer));
        ledger.customerSynced(customer);
    }

    /** @return null if the licensee was created with all properties, otherwise the one that exists by now */
    private LicenseeState create(final Account account, final Customer customer) {
        if (customer.productNumber() == null) {
            throw new SyncFailedException("licensee not found");
        }
        final Map<String, String> properties = new LinkedHashMap<>(customer.properties());
        if (customer.alias() != null && !customer.alias().isBlank()) {
            properties.put("aliases", json.writeValueAsString(List.of(customer.alias())));
        }
        properties.putAll(customer.setProperties());
        final CreateResult result = licensing.get().createLicensee(account, customer.productNumber(), customer.number(),
                properties);
        if (result == CreateResult.EXISTS) {
            return licensing.get().findLicensee(account, customer.number())
                    .orElseThrow(() -> new SyncFailedException("alias already belongs to another licensee"));
        }
        ledger.licenseeExists(customer);
        done("licensee.ensure", customer, result.name());
        return null;
    }

    private void update(final Account account, final Customer customer, final LicenseeState licensee) {
        final Map<String, String> changes = new LinkedHashMap<>(customer.properties());
        changes.keySet().removeAll(licensee.properties().keySet());
        changes.putAll(customer.setProperties());
        changes.forEach((name, value) -> {
            licensing.get().setLicenseeProperty(account, customer.number(), name, value);
            done("licensee.setProperty", customer, "updated");
        });
    }

    private static void done(final String operation, final Customer customer, final String outcome) {
        LOG.info("source={} {} number={} outcome={}", customer.source(), operation, mask(customer.number()), outcome);
    }
}
