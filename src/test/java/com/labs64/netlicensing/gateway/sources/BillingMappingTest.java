package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.labs64.netlicensing.gateway.inbox.EventFailedException;

class BillingMappingTest {

    private final SourceTestSupport billing =
            new SourceTestSupport("billing", Map.of("pro", "E1", "pro-monthly", "E2"));

    private static String sample(final String name) {
        return SourceTestSupport.read("samples/billing/" + name + ".json");
    }

    private static String charge(final String id, final String period) {
        return sample("charge-paid").replace("ch-1", id).replace("2026-12", period);
    }

    private static String oneTime(final String subscription) {
        return sample("charge-paid").replaceAll("\n  \"subscription\": [^\n]*", subscription);
    }

    @Test
    void aFirstChargeCreatesTheCustomerWithAliasAndLinkAndTheLicenses() {
        billing.send(sample("charge-paid"));

        assertThat(billing.nlic.licensees.get("acc-1")).containsEntry("aliases", "[\"jane@example.com\"]");
        assertThat(billing.nlic.activeLicenses()).containsExactly("ch-1-pro-monthly-1", "ch-1-pro-monthly-2");
        assertThat(billing.links()).containsExactly("acc-1 mycrm crm-77");
    }

    @Test
    void aRenewalInANewPeriodIsLicensed() {
        billing.send(sample("charge-paid"));

        billing.send(charge("ch-2", "2027-01"));

        assertThat(billing.nlic.activeLicenses()).hasSize(4).contains("ch-2-pro-monthly-1", "ch-2-pro-monthly-2");
    }

    @Test
    void aSecondChargeInOnePeriodCreatesNothingAndItsRefundReportsNothing() {
        billing.send(sample("charge-paid"));
        billing.send(charge("ch-2", "2026-12"));
        assertThat(billing.nlic.activeLicenses()).containsExactly("ch-1-pro-monthly-1", "ch-1-pro-monthly-2");

        billing.send(sample("charge-refunded").replace("ch-1", "ch-2"));

        assertThat(billing.nlic.activeLicenses()).hasSize(2);
        assertThat(billing.problems()).isEmpty();
    }

    @Test
    void aRefundWithoutItemsOfAChargeWithoutLicensesReportsNothing() {
        billing.send(sample("charge-paid"));
        billing.send(charge("ch-2", "2026-12"));

        billing.send(sample("charge-refunded").replace("ch-1", "ch-2")
                .replaceAll(",\\s*\"items\": \\[[^]]*\\]", ""));

        assertThat(billing.nlic.activeLicenses()).hasSize(2);
        assertThat(billing.problems()).isEmpty();
    }

    @Test
    void theSameChargeAgainCreatesNothingMore() {
        billing.send(sample("charge-paid"));
        billing.send(sample("charge-paid").replace("evt-1", "evt-9"));

        assertThat(billing.nlic.licenses).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "\n  \"subscription\": null,", "\n  \"subscription\": { \"id\": \"sub-1\" },",
            "\n  \"subscription\": { \"id\": \"sub-1\", \"period\": null }," })
    void aChargeWithoutASubscriptionPeriodIsAOneTimePurchase(final String subscription) {
        billing.send(oneTime(subscription));
        billing.send(oneTime(subscription).replace("ch-1", "ch-2"));

        assertThat(billing.nlic.activeLicenses()).hasSize(4);
    }

    @ParameterizedTest
    @ValueSource(strings = { "\n  \"subscription\": \"sub-1\",",
            "\n  \"subscription\": { \"id\": \"sub-1\", \"period\": 12 },",
            "\n  \"subscription\": { \"period\": \"2026-12\" }," })
    void aSubscriptionOfTheWrongShapeFailsTheCharge(final String subscription) {
        assertThatThrownBy(() -> billing.send(oneTime(subscription))).isInstanceOf(EventFailedException.class)
                .hasMessageContaining("billing.yaml:");

        assertThat(billing.nlic.licensees).isEmpty();
    }

    @Test
    void emailAndLinksAreOptional() {
        billing.send(sample("charge-paid").replaceAll("\"acc-1\",[^\n]*", "\"acc-1\" },"));

        assertThat(billing.nlic.licensees.get("acc-1")).doesNotContainKey("aliases");
        assertThat(billing.nlic.activeLicenses()).hasSize(2);
        assertThat(billing.links()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "[null]" })
    void aPurchaseWithoutItemsFailsAndCanBeSentAgain(final String items) {
        final String body = sample("charge-paid").replaceAll("\"items\": \\[[^]]*\\]", "\"items\": " + items);
        assertThat(body).contains("\"items\": " + items);

        billing.receive(body);

        assertThat(billing.state("evt-1")).isEqualTo("FAILED");
        for (final String table : List.of("license_grant", "customer", "customer_link", "claim")) {
            assertThat(billing.count(table)).as(table).isZero();
        }

        billing.receive(sample("charge-paid"));

        assertThat(billing.state("evt-1")).isEqualTo("APPLIED");
        assertThat(billing.nlic.activeLicenses()).hasSize(2);
    }

    @Test
    void theSameProductOnTwoLinesOfARefundFailsAndRevokesNothing() {
        billing.send(sample("charge-paid"));
        final String line = "{ \"product\": \"pro-monthly\", \"quantity\": 1 }";
        final String refund = sample("charge-refunded").replace(line, line + ", " + line);
        assertThat(refund).contains(line + ", " + line);

        assertThatThrownBy(() -> billing.send(refund)).isInstanceOf(EventFailedException.class)
                .hasMessageContaining("twice");

        assertThat(billing.revokedProducts()).isEmpty();
        assertThat(billing.nlic.activeLicenses()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "[null]" })
    void aSecondChargeOfAPeriodWithoutItemsFails(final String items) {
        billing.receive(sample("charge-paid"));

        billing.receive(charge("ch-2", "2026-12").replace("evt-1", "evt-2")
                .replaceAll("\"items\": \\[[^]]*\\]", "\"items\": " + items));

        assertThat(billing.state("evt-2")).isEqualTo("FAILED");
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "[null]" })
    void aChargeWithoutItemsLeavesThePeriodFree(final String items) {
        billing.receive(sample("charge-paid").replaceAll("\"items\": \\[[^]]*\\]", "\"items\": " + items));

        billing.receive(charge("ch-2", "2026-12").replace("evt-1", "evt-2"));

        assertThat(billing.nlic.activeLicenses()).containsExactly("ch-2-pro-monthly-1", "ch-2-pro-monthly-2");
    }

    @Test
    void aPartialRefundDeactivatesTheListedUnitsOnce() {
        billing.send(sample("charge-paid"));

        billing.send(sample("charge-refunded"));
        billing.send(sample("charge-refunded"));

        assertThat(billing.nlic.activeLicenses()).containsExactly("ch-1-pro-monthly-1");
    }

    @ParameterizedTest
    @ValueSource(strings = { "", ", \"items\": null" })
    void aRefundWithoutItemsRevokesTheWholeCharge(final String items) {
        billing.send(sample("charge-paid"));

        billing.send(sample("charge-refunded").replaceAll(",\\s*\"items\": \\[[^]]*\\]", items));

        assertThat(billing.nlic.activeLicenses()).isEmpty();
        assertThat(billing.revokedProducts()).isNotEmpty();
        assertThat(billing.problems()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "[null]", "[null, null]" })
    void aRefundWithAnEmptyListOfItemsFailsAndRevokesNothing(final String items) {
        billing.send(sample("charge-paid"));
        final String refund = sample("charge-refunded").replaceAll("\"items\": \\[[^]]*\\]", "\"items\": " + items);
        assertThat(refund).contains("\"items\": " + items);

        assertThatThrownBy(() -> billing.send(refund)).isInstanceOf(EventFailedException.class)
                .hasMessageContaining("billing.yaml:");

        assertThat(billing.revokedProducts()).isEmpty();
        assertThat(billing.nlic.activeLicenses()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = { "chargeback-created", "subscription-ended" })
    void aChargebackOrAnImmediateEndRevokesTheNamedChargeOnly(final String event) {
        billing.send(sample("charge-paid"));
        billing.send(charge("ch-2", "2027-01"));

        billing.send(sample(event));

        assertThat(billing.nlic.activeLicenses()).containsExactly("ch-2-pro-monthly-1", "ch-2-pro-monthly-2");
        assertThat(billing.problems()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "charge-refunded", "chargeback-created", "subscription-ended" })
    void arrivingBeforeTheChargeItTakesEffectAndReportsNothing(final String event) {
        billing.send(sample(event));
        assertThat(billing.problems()).isEmpty();

        billing.send(sample("charge-paid"));

        assertThat(billing.nlic.activeLicenses()).hasSize("charge-refunded".equals(event) ? 1 : 0);
        assertThat(billing.problems()).isEmpty();
    }
}
