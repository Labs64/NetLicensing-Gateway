package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.labs64.netlicensing.gateway.inbox.EventFailedException;

class ShopMappingTest {

    private final SourceTestSupport shop = new SourceTestSupport("shop", Map.of("pro", "E1", "pro-monthly", "E2"));

    private static String sample(final String name) {
        return SourceTestSupport.read("samples/shop/" + name + ".json");
    }

    private static String wholeRefund() {
        return sample("order-refunded").replaceAll(",\\s*\"items\": \\[[^]]*\\]", "");
    }

    @Test
    void aPaidOrderCreatesTheCustomerWithAliasAndLinkAndOneLicensePerUnit() {
        shop.send(sample("order-paid"));

        assertThat(shop.nlic.licensees.get("acc-1")).containsEntry("aliases", "[\"jane@example.com\"]");
        assertThat(shop.nlic.activeLicenses()).containsExactly("ord-1-pro-1", "ord-1-pro-2", "ord-1-pro-3");
        assertThat(shop.links()).containsExactly("acc-1 mycrm crm-77");
    }

    @ParameterizedTest
    @ValueSource(strings = { "", ", \"email\": null, \"links\": null", ", \"links\": []" })
    void emailAndLinksAreOptional(final String rest) {
        shop.send(sample("order-paid").replaceAll("\"acc-1\",[^\n]*", "\"acc-1\"" + rest + " },"));

        assertThat(shop.nlic.licensees.get("acc-1")).doesNotContainKey("aliases");
        assertThat(shop.nlic.activeLicenses()).hasSize(3);
        assertThat(shop.links()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "[null]" })
    void aPurchaseWithoutItemsFailsAndCanBeSentAgain(final String items) {
        final String body = sample("order-paid").replaceAll("\"items\": \\[[^]]*\\]", "\"items\": " + items);
        assertThat(body).contains("\"items\": " + items);

        shop.receive(body);

        assertThat(shop.state("evt-1")).isEqualTo("FAILED");
        for (final String table : List.of("license_grant", "customer", "customer_link", "claim")) {
            assertThat(shop.count(table)).as(table).isZero();
        }

        shop.receive(sample("order-paid"));

        assertThat(shop.state("evt-1")).isEqualTo("APPLIED");
        assertThat(shop.nlic.activeLicenses()).hasSize(3);
    }

    @Test
    void theSameProductOnTwoLinesOfARefundFailsAndRevokesNothing() {
        shop.send(sample("order-paid"));
        final String line = "{ \"product\": \"pro\", \"quantity\": 1 }";
        final String refund = sample("order-refunded").replace(line, line + ", " + line);
        assertThat(refund).contains(line + ", " + line);

        assertThatThrownBy(() -> shop.send(refund)).isInstanceOf(EventFailedException.class)
                .hasMessageContaining("twice");

        assertThat(shop.revokedProducts()).isEmpty();
        assertThat(shop.nlic.activeLicenses()).hasSize(3);
    }

    @Test
    void aPartialRefundDeactivatesTheListedUnitsOnce() {
        shop.send(sample("order-paid"));

        shop.send(sample("order-refunded"));
        shop.send(sample("order-refunded"));

        assertThat(shop.nlic.activeLicenses()).containsExactly("ord-1-pro-1", "ord-1-pro-2");
        assertThat(shop.problems()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", ", \"items\": null" })
    void aRefundWithoutItemsRevokesTheWholeOrder(final String items) {
        shop.send(sample("order-paid").replace("\"quantity\": 3 }",
                "\"quantity\": 3 }, { \"product\": \"pro-monthly\", \"quantity\": 1 }"));

        shop.send(wholeRefund().replace("\"ord-1\"", "\"ord-1\"" + items));

        assertThat(shop.nlic.activeLicenses()).isEmpty();
        assertThat(shop.revokedProducts()).isNotEmpty();
        assertThat(shop.problems()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "[]", "[null]", "[null, null]" })
    void aRefundWithAnEmptyListOfItemsFailsAndRevokesNothing(final String items) {
        shop.send(sample("order-paid"));
        final String refund = sample("order-refunded").replaceAll("\"items\": \\[[^]]*\\]", "\"items\": " + items);
        assertThat(refund).contains("\"items\": " + items);

        assertThatThrownBy(() -> shop.send(refund)).isInstanceOf(EventFailedException.class)
                .hasMessageContaining("shop.yaml:");

        assertThat(shop.revokedProducts()).isEmpty();
        assertThat(shop.nlic.activeLicenses()).hasSize(3);
    }

    @Test
    void aRefundMayArriveBeforeItsOrder() {
        shop.send(sample("order-refunded"));
        shop.send(sample("order-paid"));

        assertThat(shop.nlic.activeLicenses()).containsExactly("ord-1-pro-1", "ord-1-pro-2");
        assertThat(shop.problems()).isEmpty();
    }

    @Test
    void aWholeRefundOfAnUnknownOrderIsReportedOnce() {
        shop.send(wholeRefund());

        assertThat(shop.problems()).hasSize(1).allMatch(problem -> problem.endsWith("purchase not found"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"quantity\": \"many\"", "\"quantity\": [1]", "\"quantity\": null", "\"x\": 1" })
    void aBadQuantityFailsTheWholeOrder(final String quantity) {
        final String body = sample("order-paid").replace("\"quantity\": 3 }",
                "\"quantity\": 3 }, { \"product\": \"pro-monthly\", " + quantity + " }");

        assertThatThrownBy(() -> shop.send(body)).isInstanceOf(EventFailedException.class);

        assertThat(shop.nlic.licensees).isEmpty();
        assertThat(shop.links()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"email\": 5", "\"email\": {}", "\"links\": \"crm-77\"", "\"links\": [\"crm-77\"]" })
    void anOptionalFieldOfTheWrongTypeFailsWithItsLocation(final String field) {
        final String body = sample("order-paid").replaceAll("\"acc-1\",[^\n]*", "\"acc-1\", " + field + " },");

        assertThatThrownBy(() -> shop.send(body)).isInstanceOf(EventFailedException.class)
                .hasMessageContaining("shop.yaml:");
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"all\"", "{}", "5", "\"\"" })
    void refundItemsOfTheWrongTypeRevokeNothing(final String items) {
        shop.send(sample("order-paid"));

        assertThatThrownBy(() -> shop.send(wholeRefund().replace("\"ord-1\"", "\"ord-1\", \"items\": " + items)))
                .isInstanceOf(EventFailedException.class);

        assertThat(shop.nlic.activeLicenses()).hasSize(3);
    }
}
