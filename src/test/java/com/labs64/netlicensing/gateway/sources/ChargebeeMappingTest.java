package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ChargebeeMappingTest {

    private final SourceTestSupport source = new SourceTestSupport("chargebee",
            Map.of("pro-monthly", "E1", "cloud-storage", "E2"));

    private static String sample(final String name) {
        return SourceTestSupport.read("samples/chargebee/" + name + ".json");
    }

    @Test
    void aPaidInvoiceCreatesOneLicensePerUnit() {
        source.send(sample("payment-succeeded"));
        source.send(sample("payment-succeeded"));

        assertThat(source.nlic.licensees.get("cbdemo_jane")).containsEntry("aliases", "[\"jane@example.com\"]");
        assertThat(source.nlic.activeLicenses()).containsExactlyInAnyOrder("cb-1001-li_1-1", "cb-1001-li_1-2",
                "cb-1001-li_2-1");
    }

    @Test
    void aFullRefundDeactivatesTheInvoiceAlsoWhenItArrivesFirst() {
        source.send(sample("payment-refunded"));
        source.send(sample("payment-succeeded"));

        assertThat(source.nlic.activeLicenses()).isEmpty();
    }

    @Test
    void aPartialRefundChangesNothing() {
        source.send(sample("payment-succeeded"));
        source.send(sample("payment-refunded").replace("\"1001\", \"total\": 3000 }", "\"1001\", \"total\": 100 }"));

        assertThat(source.nlic.activeLicenses()).hasSize(3);
    }

    @Test
    void anInvoiceThatIsNotFullyPaidCreatesNothing() {
        source.send(sample("payment-succeeded").replace("\"paid\"", "\"payment_due\""));

        assertThat(source.nlic.activeLicenses()).isEmpty();
    }

    @Test
    void theSameProductTwiceOnOneInvoiceIsLicensedTwice() {
        source.send(sample("payment-succeeded").replace("\"cloud-storage\"", "\"pro-monthly\""));

        assertThat(source.nlic.activeLicenses()).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"metered\": true, \"quantity\": 5000", "\"quantity\": 0" })
    void aMeteredOrEmptyLineDoesNotHoldBackTheOthers(final String quantity) {
        source.send(sample("payment-succeeded").replace("\"quantity\": 1", quantity));

        assertThat(source.nlic.activeLicenses()).containsExactlyInAnyOrder("cb-1001-li_1-1", "cb-1001-li_1-2");
    }

    @Test
    void aCreditNoteThatIsOnlyPartlyPaidOutChangesNothing() {
        source.send(sample("payment-succeeded"));
        source.send(sample("payment-refunded").replace("\"refunded\",", "\"refund_due\","));

        assertThat(source.nlic.activeLicenses()).hasSize(3);
    }

    @Test
    void anEventWithoutAnInvoiceDoesNothing() {
        source.receive(sample("payment-succeeded").replace("\"invoice\"", "\"other\""));

        assertThat(source.state("ev_1001")).isNotEqualTo("FAILED");
        assertThat(source.count("license_grant")).isZero();
    }

    @Test
    void theLinesOfProductCatalogOneAreLicensed() {
        source.send(sample("payment-succeeded").replace("plan_item_price", "plan").replace("addon_item_price", "addon")
                .replace("\"line_items\": [", "\"line_items\": [ { \"entity_type\": \"plan_setup\", "
                        + "\"entity_id\": \"pro-monthly\", \"id\": \"li_0\" }, { \"entity_type\": \"adhoc\", "
                        + "\"id\": \"li_9\" },"));

        assertThat(source.nlic.activeLicenses()).hasSize(3);
    }
}
