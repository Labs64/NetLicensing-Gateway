package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.labs64.netlicensing.gateway.engine.EventFailedException;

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
        assertThat(fs.nlic.licensees.get("acc-1")).containsEntry("aliases", "[\"jane@example.com\"]")
                .containsEntry("fsSeq_sub-1", "1");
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
        assertThat(fs.nlic.licensees.get("acc-1")).containsEntry("fsSeq_sub-1", "2");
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
    void replayedOrderDoesNotMoveTheSequenceBack() {
        fs.send(sample("order-completed"));
        fs.send(sample("charge-completed"));

        fs.send(sample("order-completed"));

        assertThat(fs.nlic.licensees.get("acc-1")).containsEntry("fsSeq_sub-1", "2");
    }

    @Test
    void partialReturnDeactivatesTheReturnedQuantityOnce() {
        fs.send(sample("order-completed"));

        fs.send(sample("return-created"));
        fs.send(sample("return-created"));

        assertThat(fs.nlic.activeLicenses()).hasSize(4).doesNotContain("ord-1-cloud-storage-3");
    }

    @Test
    void chargebackDeactivatesEveryUnitAndReplayReactivatesNothing() {
        fs.send(sample("order-completed"));

        fs.send(sample("chargeback-created"));
        fs.send(sample("order-completed"));

        assertThat(fs.nlic.activeLicenses()).isEmpty();
    }

    @Test
    void testEventsAreSkippedByDefault() {
        fs.send(sample("order-completed").replace("\"live\": true", "\"live\": false"));

        assertThat(fs.nlic.licensees).isEmpty();
    }
}
