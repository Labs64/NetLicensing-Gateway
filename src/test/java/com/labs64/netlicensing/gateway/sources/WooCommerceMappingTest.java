package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class WooCommerceMappingTest {

    private final SourceTestSupport source = new SourceTestSupport("woocommerce",
            Map.of("pro-monthly", "E1", "cloud-storage", "E2"));

    private static String sample(final String name) {
        return SourceTestSupport.read("samples/woocommerce/" + name + ".json");
    }

    @Test
    void aCompletedOrderCreatesOneLicensePerUnit() {
        source.send(sample("order-completed"));

        assertThat(source.nlic.licensees.get("woo-42")).containsEntry("aliases", "[\"jane@example.com\"]");
        assertThat(source.nlic.activeLicenses()).containsExactlyInAnyOrder("woo-1001-11-1", "woo-1001-11-2",
                "woo-1001-12-1");
    }

    @Test
    void aRefundedOrderDeactivatesEverythingAlsoWhenItArrivesFirst() {
        source.send(sample("order-refunded"));
        source.send(sample("order-completed"));

        assertThat(source.nlic.activeLicenses()).isEmpty();
    }

    @Test
    void aCancelledOrderThatWasNeverCompletedIsNotAProblem() {
        source.send(sample("order-completed").replace("\"completed\"", "\"cancelled\""));

        assertThat(source.problems()).isEmpty();
    }

    @Test
    void otherStatusesDoNothing() {
        source.send(sample("order-completed").replace("\"completed\"", "\"processing\""));

        assertThat(source.nlic.activeLicenses()).isEmpty();
    }

    @Test
    void aGuestOrderFailsAsThereIsNoCustomerToLicense() {
        source.receive(sample("order-completed").replace("\"customer_id\": 42", "\"customer_id\": 0"));

        assertThat(source.state("1001-completed")).isEqualTo("FAILED");
        assertThat(source.count("license_grant")).isZero();
    }

    @Test
    void anOrderCancelledUnpaidAndPaidLaterIsLicensed() {
        source.send(sample("order-cancelled"));
        source.send(sample("order-completed"));

        assertThat(source.nlic.activeLicenses()).hasSize(3);
    }

    @Test
    void anOrderCancelledAfterItWasCompletedIsDeactivated() {
        source.send(sample("order-completed"));
        source.send(sample("order-refunded").replace("\"refunded\"", "\"cancelled\""));

        assertThat(source.nlic.activeLicenses()).isEmpty();
    }

    @Test
    void aRefundDeactivatesAlsoWhenTheProductHasLostItsSku() {
        source.send(sample("order-completed"));
        source.send(sample("order-refunded").replace("\"pro-monthly\"", "null").replace("\"cloud-storage\"", "\"\""));

        assertThat(source.nlic.activeLicenses()).isEmpty();
        assertThat(source.problems()).isEmpty();
    }

    @Test
    void aLineWithoutASkuDoesNotHoldBackTheOthers() {
        source.receive(sample("order-completed").replace("\"cloud-storage\"", "null"));

        assertThat(source.nlic.activeLicenses()).containsExactlyInAnyOrder("woo-1001-11-1", "woo-1001-11-2");
        assertThat(source.problems()).isEmpty();
    }

    @Test
    void aGuestOrderIsLicensedOnceItIsGivenACustomer() {
        source.receive(sample("order-completed").replace("\"customer_id\": 42", "\"customer_id\": 0"));
        source.receive(sample("order-completed"));

        assertThat(source.state("1001-completed")).isNotEqualTo("FAILED");
        assertThat(source.nlic.activeLicenses()).hasSize(3);
    }
}
