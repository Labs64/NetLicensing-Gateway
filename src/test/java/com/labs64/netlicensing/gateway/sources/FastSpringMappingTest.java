package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.labs64.netlicensing.gateway.inbox.EventFailedException;

class FastSpringMappingTest {

    private final SourceTestSupport fs = new SourceTestSupport("fastspring",
            Map.of("cloud-storage", "E1", "pro-monthly", "E2", "addon", "E3"));

    private static String sample(final String name) {
        return SourceTestSupport.read("samples/fastspring/" + name + ".json");
    }

    @Test
    void orderCreatesAccountLicenseeAndOneLicensePerUnit() {
        fs.send(sample("order-completed"));

        assertThat(fs.nlic.licensees).containsOnlyKeys("acc-1");
        assertThat(fs.nlic.licensees.get("acc-1")).containsEntry("aliases", "[\"jane@example.com\"]");
        assertThat(fs.nlic.licenses).containsOnlyKeys("ord-1-cloud-storage-1", "ord-1-cloud-storage-2",
                "ord-1-cloud-storage-3", "ord-1-pro-monthly-1", "ord-1-pro-monthly-2");
    }

    @Test
    void trialGetsNoLicense() {
        fs.send(sample("order-completed").replace("\"active\"", "\"trial\""));

        assertThat(fs.nlic.licenses).hasSize(3);
    }

    @Test
    void customerEmailIsTheFallbackAndNoEmailStillWorks() {
        final String noContact = sample("order-completed").replaceAll("(?s)\"contact\": \\{[^}]*\\}", "\"x\": 1");

        fs.send(noContact);

        assertThat(fs.nlic.licensees.get("acc-1")).doesNotContainKey("aliases");
    }

    @Test
    void customerEmailIsUsedWithoutAccountContact() {
        final String body = sample("order-completed")
                .replaceAll("(?s)\"contact\": \\{[^}]*\\}", "\"x\": 1")
                .replace("\"reference\"", "\"customer\": {\"email\": \"joe@example.com\"}, \"reference\"");

        fs.send(body);

        assertThat(fs.nlic.licensees.get("acc-1")).containsEntry("aliases", "[\"joe@example.com\"]");
    }

    @Test
    void unexpandedAccountFails() {
        final String body = sample("order-completed").replaceAll("(?s)\"account\": \\{.*?\\}\\s*\\}",
                "\"account\": \"acc-1\"");

        assertThatThrownBy(() -> fs.send(body)).isInstanceOf(EventFailedException.class);
    }

    @Test
    void renewalCreatesLicensesOnceAndSameSequenceDoesNot() {
        fs.send(sample("order-completed"));

        fs.send(sample("charge-completed"));
        fs.send(sample("charge-completed").replace("ord-2", "ord-3"));

        assertThat(fs.nlic.licenses).containsKeys("ord-2-pro-monthly-1", "ord-2-pro-monthly-2")
                .doesNotContainKeys("ord-3-pro-monthly-1");
    }

    @Test
    void renewalAcceptsAnExpandedItemSubscriptionAndFallsBackToTheSubscriptionProduct() {
        fs.send(sample("order-completed"));

        fs.send(sample("charge-completed").replace("\"subscription\": \"sub-1\"",
                "\"subscription\": {\"id\": \"sub-1\"}"));
        fs.send(sample("charge-completed").replace("ord-2", "ord-4").replace("\"sequence\": 2", "\"sequence\": 3")
                .replace("\"subscription\": \"sub-1\"", "\"subscription\": \"other\""));

        assertThat(fs.nlic.licenses).containsKeys("ord-2-pro-monthly-1", "ord-4-pro-monthly-2");
    }

    private static final String ADDON =
            ", {\"product\": \"addon\", \"quantity\": 1, \"parentSubscription\": \"sub-1\"}";

    private static String withAddon(final String body) {
        // the last bracket closes "events", the one before it closes "items"
        final int end = body.lastIndexOf(']', body.lastIndexOf(']') - 1);
        return body.substring(0, end) + ADDON + body.substring(end);
    }

    private static String renewalWithAddon() {
        return sample("charge-completed").replace("\"subscription\": \"sub-1\"\n",
                "\"subscription\": \"sub-1\"\n }" + ADDON.substring(0, ADDON.length() - 1) + "\n");
    }

    @Test
    void addOnsRenewWithTheirSubscriptionAndKeepTheirOwnQuantity() {
        fs.send(withAddon(sample("order-completed")));
        fs.send(renewalWithAddon());

        assertThat(fs.nlic.licenses).containsKeys("ord-1-addon-1", "ord-2-addon-1", "ord-2-pro-monthly-2")
                .doesNotContainKey("ord-2-addon-2");
    }

    @Test
    void addOnsOfATrialGetNoLicenseYet() {
        fs.send(withAddon(sample("order-completed").replace("\"active\"", "\"trial\"")));

        assertThat(fs.nlic.licenses).hasSize(3).doesNotContainKey("ord-1-addon-1");
    }

    @Test
    void failedChargeCreatesNothing() {
        fs.send(sample("order-completed"));

        fs.send(sample("charge-completed").replace("\"successful\"", "\"failed\""));

        assertThat(fs.nlic.licenses).hasSize(5);
    }

    @Test
    void aReplayedOrderDoesNotFreeThePeriod() {
        fs.send(sample("order-completed"));
        fs.send(sample("charge-completed"));

        fs.send(sample("order-completed"));
        fs.send(sample("charge-completed").replace("ord-2", "ord-3"));

        assertThat(fs.nlic.licenses).hasSize(7);
    }

    @Test
    void aMidPeriodChargeCreatesNothing() {
        fs.send(sample("order-completed"));

        fs.send(charge("ord-9", 1));

        assertThat(fs.nlic.licenses).hasSize(5);
    }

    @Test
    void anOrderFollowedByItsOwnChargeCreatesNothingMore() {
        fs.send(sample("order-completed"));

        fs.send(charge("ord-1", 1));

        assertThat(fs.nlic.licenses).hasSize(5);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"order\": { | \"order\": { \"isScsProratedOrder\": true,",
            "\"items\": [ | \"items\": [ { \"product\": \"x\", \"proratedItemProratedCharge\": 12.5 },",
            "\"items\": [ | \"items\": [ { \"product\": \"x\", \"proratedItemCreditAmount\": 3 }," })
    void aChargeForAPlanChangeCreatesNothingAndLeavesThePeriodFree(final String from, final String to) {
        fs.send(sample("order-completed"));
        final String proration = charge("ord-9", 2).replace(from, to);
        assertThat(proration).isNotEqualTo(charge("ord-9", 2));

        fs.send(proration);
        assertThat(fs.nlic.licenses).hasSize(5);

        fs.send(charge("ord-2", 2));
        assertThat(fs.nlic.licenses).hasSize(7).containsKeys("ord-2-pro-monthly-1");
    }

    @Test
    void theFallbackProductMayBeAnExpandedObject() {
        fs.send(sample("order-completed"));
        final String body = charge("ord-4", 2).replace("\"subscription\": \"sub-1\"", "\"subscription\": \"other\"")
                .replaceAll("\"product\": \"pro-monthly\",(\\s*\"quantity\": 2,?\\s*\"sequence\")",
                        "\"product\": {\"product\": \"pro-monthly\"},$1");

        fs.send(body);

        assertThat(fs.nlic.licenses).containsKeys("ord-4-pro-monthly-1");
    }

    @Test
    void knownLimitAMidPeriodChargeBeforeTheRenewalTakesItsPeriod() {
        fs.send(sample("order-completed"));

        fs.send(charge("ord-9", 2).replace("\"quantity\": 2", "\"quantity\": 1"));
        fs.send(charge("ord-2", 2).replace("\"quantity\": 2", "\"quantity\": 5"));

        // the 5 of the renewal would be right, but this charge does not carry the marks of a plan change
        assertThat(fs.nlic.activeLicenses()).hasSize(6).contains("ord-9-pro-monthly-1")
                .noneMatch(license -> license.startsWith("ord-2"));
    }

    @Test
    void knownLimitAMidPeriodChargeBeforeTheFirstOrderIsLicensedToo() {
        fs.send(charge("ord-9", 1).replace("\"quantity\": 2", "\"quantity\": 1"));
        fs.send(sample("order-completed"));

        // only the 2 of the order would be right
        assertThat(fs.nlic.activeLicenses()).filteredOn(license -> license.contains("pro-monthly"))
                .containsExactly("ord-1-pro-monthly-1", "ord-1-pro-monthly-2", "ord-9-pro-monthly-1");
    }

    @Test
    void aSubscriptionWithoutASequenceIsLicensedAndClaimsNoPeriod() {
        final String order = sample("order-completed").replaceAll(",\\s*\"sequence\": 1", "");
        assertThat(order).doesNotContain("sequence");
        fs.send(order);
        assertThat(fs.nlic.activeLicenses()).hasSize(5);

        fs.send(charge("ord-2", 1));

        assertThat(fs.nlic.activeLicenses()).hasSize(7);
    }

    @ParameterizedTest
    @CsvSource({ "order-completed,return-created", "return-created,order-completed" })
    void aFullRefundOfOneItemLeavesTheOthersWhateverComesFirst(final String first, final String second) {
        fs.send(sample(first));
        fs.send(sample(second));

        assertThat(fs.nlic.activeLicenses()).containsExactly("ord-1-pro-monthly-1", "ord-1-pro-monthly-2");
        assertThat(fs.problems()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Full Refund | Partial Refund",
            "\"refundSourceComponent\": \"refund\" | \"refundSourceComponent\": \"subscription_plan_change\"" })
    void anAmountOnlyOrPlanChangeRefundChangesNothing(final String from, final String to) {
        fs.send(sample("order-completed"));
        final String body = sample("return-created").replace(from, to);
        assertThat(body).isNotEqualTo(sample("return-created"));

        fs.send(body);

        assertThat(fs.nlic.activeLicenses()).hasSize(5);
        assertThat(fs.problems()).isEmpty();
    }

    @Test
    void aLateRenewalStillGetsItsLicense() {
        fs.send(sample("order-completed"));

        fs.send(charge("ord-3", 3));
        fs.send(charge("ord-2", 2));

        assertThat(fs.nlic.activeLicenses()).hasSize(9).contains("ord-3-pro-monthly-1", "ord-3-pro-monthly-2",
                "ord-2-pro-monthly-1", "ord-2-pro-monthly-2");
    }

    @Test
    void chargeBeforeItsOrderGivesTheSameLicenses() {
        fs.send(charge("ord-1", 1));
        fs.send(sample("order-completed"));

        assertThat(fs.nlic.activeLicenses()).containsExactly("ord-1-cloud-storage-1", "ord-1-cloud-storage-2",
                "ord-1-cloud-storage-3", "ord-1-pro-monthly-1", "ord-1-pro-monthly-2");
        assertThat(fs.nlic.licensees.get("acc-1")).containsEntry("aliases", "[\"jane@example.com\"]");
    }

    @Test
    void aFailedChargeLeavesThePeriodFree() {
        fs.send(sample("order-completed"));

        fs.send(charge("ord-2", 2).replace("\"successful\"", "\"failed\""));
        fs.send(charge("ord-3", 2));

        assertThat(fs.nlic.activeLicenses()).hasSize(7).contains("ord-3-pro-monthly-1", "ord-3-pro-monthly-2");
    }

    @Test
    void aTrialLeavesThePeriodFree() {
        fs.send(sample("order-completed").replace("\"active\"", "\"trial\""));

        fs.send(charge("ord-2", 1));

        assertThat(fs.nlic.activeLicenses()).hasSize(5).contains("ord-2-pro-monthly-1", "ord-2-pro-monthly-2");
    }

    private static String charge(final String order, final int sequence) {
        return sample("charge-completed").replace("ord-2", order)
                .replace("\"sequence\": 2", "\"sequence\": " + sequence);
    }

    @ParameterizedTest
    @CsvSource({ "O,R,C", "O,C,R", "R,O,C", "R,C,O", "C,O,R", "C,R,O" })
    void anyOrderOfOrderRefundAndChargebackEndsTheSame(final String first, final String second, final String third) {
        final Map<String, String> events = Map.of("O", "order-completed", "R", "return-created",
                "C", "chargeback-created");

        List.of(first, second, third).forEach(event -> fs.send(sample(events.get(event))));

        assertThat(fs.nlic.activeLicenses()).isEmpty();
        assertThat(fs.problems()).isEmpty();
    }

    @Test
    void aReturnSentTwiceDeactivatesTheItemOnce() {
        fs.send(sample("order-completed"));

        fs.send(sample("return-created"));
        fs.send(sample("return-created"));

        assertThat(fs.nlic.activeLicenses()).containsExactly("ord-1-pro-monthly-1", "ord-1-pro-monthly-2");
    }

    @Test
    void aReturnThatListsAProductOnTwoLinesDeactivatesTheItem() {
        fs.send(sample("order-completed"));
        final String twoLines = sample("return-created").replaceAll("(?s)(\\{\\s*\"product\".*?\\})", "$1, $1");
        assertThat(twoLines.split("\"cloud-storage\"", -1)).hasSize(3);

        fs.send(twoLines);

        assertThat(fs.nlic.activeLicenses()).containsExactly("ord-1-pro-monthly-1", "ord-1-pro-monthly-2");
        assertThat(fs.problems()).isEmpty();
    }

    @Test
    void refundsOfAnOrderLicensedBefore31TakeAwayWhatIsLeft() {
        fs.nlic.licensees.put("acc-1", new HashMap<>());
        for (int unit = 1; unit <= 3; unit++) {
            fs.nlic.createLicense(null, "acc-1", "E1", "ord-1-cloud-storage-" + unit, Map.of());
        }
        fs.nlic.deactivateLicense(null, "ord-1-cloud-storage-3", "ret-0");

        fs.send(sample("return-created"));
        fs.send(sample("return-created"));
        assertThat(fs.nlic.activeLicenses()).isEmpty();
        assertThat(fs.problems()).isEmpty();

        fs.send(sample("chargeback-created"));
        assertThat(fs.nlic.activeLicenses()).isEmpty();
        assertThat(fs.problems()).isEmpty();
    }

    @Test
    void chargebackDeactivatesEveryUnitAndReplayReactivatesNothing() {
        fs.send(sample("order-completed"));

        fs.send(sample("chargeback-created"));
        fs.send(sample("order-completed"));

        assertThat(fs.nlic.activeLicenses()).isEmpty();
    }

    @Test
    void aChargebackNamesTheProductOfEachLicense() {
        fs.send(sample("chargeback-created"));

        assertThat(fs.revokedProducts()).containsExactlyInAnyOrder("cloud-storage", "pro-monthly", "addon");
    }

    @Test
    void testEventsAreSkippedByDefault() {
        fs.send(sample("order-completed").replace("\"live\": true", "\"live\": false"));

        assertThat(fs.nlic.licensees).isEmpty();
    }
}
