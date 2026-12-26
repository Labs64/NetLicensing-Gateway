package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class ShopifyMappingTest {

    private final SourceTestSupport source = new SourceTestSupport("shopify",
            Map.of("pro-monthly", "E1", "cloud-storage", "E2"));

    private static String sample(final String name) {
        return SourceTestSupport.read("samples/shopify/" + name + ".json");
    }

    @Test
    void aPaidOrderCreatesOneLicensePerUnitOnce() {
        source.send(sample("order-paid"));
        source.send(sample("order-paid"));

        assertThat(source.nlic.licensees.get("7000000001")).containsEntry("aliases", "[\"jane@example.com\"]");
        assertThat(source.nlic.activeLicenses()).containsExactlyInAnyOrder("shopify-5000000001-8000000001-1",
                "shopify-5000000001-8000000001-2", "shopify-5000000001-8000000002-1");
    }

    @Test
    void aRefundDeactivatesTheReturnedUnitsAlsoWhenItArrivesFirst() {
        source.send(sample("refund-created"));
        source.send(sample("order-paid"));
        source.send(sample("refund-created"));

        assertThat(source.nlic.activeLicenses()).containsExactlyInAnyOrder("shopify-5000000001-8000000001-1",
                "shopify-5000000001-8000000002-1");
    }

    @Test
    void testOrdersAreSkipped() {
        source.send(sample("order-paid").replace("\"test\": false", "\"test\": true"));
        source.send(sample("refund-created").replace("\"test\": false", "\"test\": true"));

        assertThat(source.nlic.activeLicenses()).isEmpty();
        assertThat(source.problems()).isEmpty();
    }

    @Test
    void anOrderThatIsNotPaidDoesNothing() {
        source.send(sample("order-paid").replace("\"paid\"", "\"pending\""));

        assertThat(source.nlic.activeLicenses()).isEmpty();
    }

    @Test
    void anOrderWithoutACustomerFails() {
        source.receive(sample("order-paid").replaceAll("\"customer\": \\{[^}]*\\},", ""));

        assertThat(source.state("5000000001")).isEqualTo("FAILED");
        assertThat(source.count("license_grant")).isZero();
    }

    @Test
    void aLineWithoutASkuDoesNotHoldBackTheOthers() {
        source.receive(sample("order-paid").replace("\"cloud-storage\"", "null"));
        source.send(sample("refund-created").replace("\"refund_line_items\": [",
                "\"refund_line_items\": [ { \"line_item_id\": 8000000002, \"quantity\": 1, \"line_item\": { \"sku\": null } },"));

        assertThat(source.nlic.activeLicenses()).containsExactly("shopify-5000000001-8000000001-1");
        assertThat(source.problems()).isEmpty();
    }

    @Test
    void anOrderWithANullCustomerFails() {
        source.receive(sample("order-paid").replaceAll("\"customer\": \\{[^}]*\\}", "\"customer\": null"));

        assertThat(source.state("5000000001")).isEqualTo("FAILED");
        assertThat(source.count("license_grant")).isZero();
    }
}
