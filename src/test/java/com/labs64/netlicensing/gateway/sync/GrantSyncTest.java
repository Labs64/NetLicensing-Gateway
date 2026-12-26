package com.labs64.netlicensing.gateway.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.labs64.netlicensing.gateway.config.Accounts;
import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.ledger.GrantRequest;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.ledger.RevocationRequest;
import com.labs64.netlicensing.gateway.ledger.RevocationRequest.Report;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.CreateResult;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;
import com.labs64.netlicensing.gateway.licensing.Licensing;
import com.labs64.netlicensing.gateway.licensing.LicensingException;

@ExtendWith(OutputCaptureExtension.class)
abstract class GrantSyncTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
    private static final String GRANT = "o1-a";
    private static final String ALIASES = "[\"jane@x.test\"]";

    private InMemoryLicensing nlic = new InMemoryLicensing();
    private DataSource dataSource;
    private JdbcClient jdbc;
    private Ledger ledger;
    private GrantSync sync;

    abstract DataSource database();

    @BeforeEach
    void open() {
        dataSource = database();
        jdbc = JdbcClient.create(dataSource);
        ledger = new Ledger(dataSource);
        sync = syncWith(nlic);
    }

    // licensees

    @Test
    void createsLicenseeOnceThenLicenses() {
        customer("jane@x.test", Map.of("tier", "gold"));
        buy("o1-a", 2);
        buy("o2-a", 1);

        syncAll(NOW);

        assertThat(nlic.licensees).isEqualTo(Map.of("c1", Map.of("tier", "gold", "aliases", ALIASES)));
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2", "o2-a-1");
        assertThat(nlic.licenses.get("o1-a-1").licensee).isEqualTo("c1");
        assertThat(nlic.licenses.get("o1-a-1").template).isEqualTo("E1");
        assertThat(nlic.licenses.get("o1-a-1").properties).isEqualTo(Map.of("p", "v"));
        assertThat(customerRow()).containsEntry("alias", null).containsEntry("synced", true);
        assertThat(count("change_log")).isEqualTo(3);
        assertThat(sync.syncNext(NOW)).isFalse();
    }

    @Test
    void anExistingLicenseeGetsOnlyMissingProperties() {
        nlic.licensees.put("c1", new HashMap<>(Map.of("tier", "silver")));
        customer("jane@x.test", Map.of("tier", "gold", "origin", "shop"));
        buy(GRANT, 1);

        syncAll(NOW);

        assertThat(nlic.licensees).isEqualTo(Map.of("c1", Map.of("tier", "silver", "origin", "shop")));
        assertThat(customerRow()).containsEntry("alias", null).containsEntry("synced", true);
    }

    @Test
    void aSetPropertyReplacesWhatNetLicensingHas() {
        nlic.licensees.put("c1", new HashMap<>(Map.of("tier", "silver")));
        customer(null, Map.of("tier", "bronze"));
        ledger.setProperty("s", "c1", "tier", "gold");
        buy(GRANT, 1);
        syncAll(NOW);
        assertThat(nlic.licensees.get("c1")).isEqualTo(Map.of("tier", "gold"));

        ledger.setProperty("s", "c1", "tier", "platinum");
        syncAll(NOW);
        assertThat(nlic.licensees.get("c1")).isEqualTo(Map.of("tier", "platinum"));
    }

    @Test
    void aNewLicenseeGetsTheSetPropertiesToo() {
        customer("jane@x.test", Map.of("tier", "bronze", "origin", "shop"));
        ledger.setProperty("s", "c1", "tier", "gold");
        buy(GRANT, 1);

        syncAll(NOW);

        assertThat(nlic.licensees.get("c1"))
                .isEqualTo(Map.of("tier", "gold", "origin", "shop", "aliases", ALIASES));
    }

    @Test
    void theAddressGoesAsSoonAsTheLicenseeExists() {
        nlic.licensees.put("c1", new HashMap<>());
        customer("jane@x.test", Map.of("tier", "gold"));
        buy(GRANT, 1);
        nlic.failAfter = 1;

        syncAll(NOW);

        assertThat(customerRow()).containsEntry("alias", null).containsEntry("synced", false);
        customer("jane@x.test", Map.of("origin", "shop"));
        assertThat(customerRow()).containsEntry("alias", null);
    }

    @Test
    void aPropertyChangedWhileOthersAreSentIsSentNext() {
        final InMemoryLicensing busy = new InMemoryLicensing() {
            @Override
            public CreateResult createLicensee(final Account account, final String productNumber,
                    final String number, final Map<String, String> properties) {
                ledger.setProperty("s", "c1", "tier", "gold");
                return super.createLicensee(account, productNumber, number, properties);
            }

            @Override
            public void setLicenseeProperty(final Account account, final String number, final String name,
                    final String value) {
                ledger.setProperty("s", "c1", "tier", "platinum");
                super.setLicenseeProperty(account, number, name, value);
            }
        };
        sync = syncWith(busy);
        customer(null, Map.of("tier", "silver"));
        buy(GRANT, 1);

        assertThat(sync.syncNext(NOW)).isTrue();
        assertThat(busy.licensees.get("c1")).isEqualTo(Map.of("tier", "gold"));
        assertThat(busy.activeLicenses()).containsExactly("o1-a-1");
        assertThat(ledger.dueGrants(NOW, 1)).hasSize(1);

        assertThat(sync.syncNext(NOW)).isTrue();
        assertThat(busy.licensees.get("c1")).isEqualTo(Map.of("tier", "platinum"));
        assertThat(sync.syncNext(NOW)).isFalse();
    }

    @Test
    void aLicenseeDeletedInNetLicensingIsCreatedForTheNextOrder() {
        customer("jane@x.test", Map.of("tier", "gold"));
        buy("o1-a", 1);
        syncAll(NOW);
        nlic.licensees.clear();

        buy("o2-a", 1);
        syncAll(NOW);

        assertThat(nlic.licensees).isEqualTo(Map.of("c1", Map.of("tier", "gold")));
        assertThat(nlic.activeLicenses()).contains("o2-a-1");
    }

    @Test
    void aMappingNeedNotNameTheLicensee() {
        buy(GRANT, 1);
        nlic.licensees.put("c1", new HashMap<>());

        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
    }

    @Test
    void aPropertyForALicenseeThatDoesNotExistIsAFailure() {
        ledger.setProperty("s", "c1", "tier", "gold");
        buy(GRANT, 1);

        syncAll(NOW);

        assertThat(grantRow(GRANT)).containsEntry("last_error", "licensee not found");
        assertThat(nlic.licensees).isEmpty();
    }

    @Test
    void aPropertyIsSentToALicenseeThatNoEventHasNamed() {
        nlic.licensees.put("c1", new HashMap<>());
        ledger.setProperty("s", "c1", "tier", "gold");

        syncAll(NOW);

        assertThat(nlic.licensees.get("c1")).isEqualTo(Map.of("tier", "gold"));
        assertThat(customerRow()).containsEntry("synced", true);
    }

    @Test
    void aPropertyWithoutALicenseeWaitsForIt() {
        ledger.setProperty("s", "c1", "tier", "gold");
        syncAll(NOW);
        assertThat(customerRow()).containsEntry("last_error", "licensee not found").containsEntry("attempts", 1);

        customer(null, Map.of());
        syncAll(NOW);

        assertThat(nlic.licensees).isEqualTo(Map.of("c1", Map.of("tier", "gold")));
        assertThat(customerRow()).containsEntry("synced", true).containsEntry("last_error", null);
    }

    @Test
    void anAliasOfAnotherLicenseeIsReported() {
        nlic.licensees.put("c0", new HashMap<>(Map.of("aliases", ALIASES)));
        customer("jane@x.test", Map.of());
        buy("o1-a", 1);
        ledger.customer("s", "P1", "c2", null, Map.of());
        ledger.grant(new GrantRequest("s", "o2-a", "c2", "a", "E1", Map.of(), 1, true));

        syncAll(NOW);

        assertThat(grantRow("o1-a")).containsEntry("last_error", "alias already belongs to another licensee");
        assertThat(nlic.activeLicenses()).containsExactly("o2-a-1");
    }

    // customers without a due grant

    @Test
    void aCustomerWithoutAGrantBecomesALicensee() {
        customer("jane@x.test", Map.of("tier", "gold"));

        syncAll(NOW);

        assertThat(nlic.licensees).isEqualTo(Map.of("c1", Map.of("tier", "gold", "aliases", ALIASES)));
        assertThat(nlic.licenses).isEmpty();
        assertThat(customerRow()).containsEntry("alias", null).containsEntry("synced", true);
        assertThat(sync.syncNext(NOW)).isFalse();
    }

    @Test
    void aCustomerWithoutAGrantMayHaveALicensee() {
        nlic.licensees.put("c1", new HashMap<>(Map.of("tier", "silver")));
        customer("jane@x.test", Map.of("tier", "gold", "origin", "shop"));

        syncAll(NOW);

        assertThat(nlic.licensees).isEqualTo(Map.of("c1", Map.of("tier", "silver", "origin", "shop")));
        assertThat(customerRow()).containsEntry("alias", null).containsEntry("synced", true);
    }

    @Test
    void aCustomerNamedAfterItsGrantWasSyncedIsSyncedToo() {
        nlic.licensees.put("c1", new HashMap<>());
        buy(GRANT, 1);
        syncAll(NOW);

        customer("jane@x.test", Map.of());
        syncAll(NOW);
        assertThat(customerRow()).containsEntry("alias", null).containsEntry("synced", true);

        customer("jane@x.test", Map.of());
        assertThat(customerRow()).containsEntry("alias", null);
        assertThat(sync.syncNext(NOW)).isFalse();
    }

    @Test
    void aFailedCustomerIsTriedAgainAndNeedsAttentionAfterFive() {
        nlic.offline = true;
        customer("jane@x.test", Map.of());
        syncAll(NOW);
        assertThat(customerRow()).containsEntry("attempts", 1).containsEntry("last_error", "Timeout");
        assertThat(nextCustomerAttempt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(sync.syncNext(NOW.plusSeconds(59))).isFalse();

        for (int attempt = 2; attempt <= 4; attempt++) {
            syncAll(nextCustomerAttempt());
        }
        assertThat(ledger.problems()).isEmpty();
        syncAll(nextCustomerAttempt());
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.kind()).isEqualTo("sync");
            assertThat(problem.reference()).isEqualTo("c1");
            assertThat(problem.reason()).isEqualTo("Timeout");
        });

        nlic.offline = false;
        syncAll(nextCustomerAttempt());
        assertThat(ledger.problems()).isEmpty();
        assertThat(nlic.licensees).containsOnlyKeys("c1");
        assertThat(customerRow()).containsEntry("attempts", 0).containsEntry("last_error", null)
                .containsEntry("next_attempt_at", null).containsEntry("alias", null);
    }

    @Test
    void aGrantThatSyncsItsCustomerResolvesTheProblemOfTheCustomer() {
        nlic.offline = true;
        customer(null, Map.of());
        for (int attempt = 1; attempt <= 5; attempt++) {
            syncAll(NOW.plusSeconds(3600L * attempt));
        }
        assertThat(ledger.problems()).hasSize(1);

        nlic.offline = false;
        buy(GRANT, 1);
        syncAll(NOW);

        assertThat(ledger.problems()).isEmpty();
        assertThat(customerRow()).containsEntry("attempts", 0);
    }

    @Test
    void aCustomerWithADueGrantIsLeftToTheGrant() {
        nlic.offline = true;
        customer(null, Map.of());
        buy(GRANT, 1);

        syncAll(NOW);

        assertThat(grantRow(GRANT)).containsEntry("attempts", 1);
        assertThat(customerRow()).containsEntry("attempts", 0).containsEntry("last_error", null);
    }

    @Test
    void grantsComeBeforeCustomers() {
        ledger.customer("s", "P1", "c0", null, Map.of());
        customer(null, Map.of());
        buy(GRANT, 1);

        assertThat(sync.syncNext(NOW)).isTrue();
        assertThat(nlic.licensees).containsOnlyKeys("c1");

        syncAll(NOW);
        assertThat(nlic.licensees).containsOnlyKeys("c0", "c1");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anotherAliasIsTriedAtOnce(final boolean withGrant) {
        nlic.licensees.put("c0", new HashMap<>(Map.of("aliases", ALIASES)));
        customer("jane@x.test", Map.of());
        if (withGrant) {
            buy(GRANT, 1);
        }
        syncAll(NOW);
        customer("jane@x.test", Map.of());
        assertThat(sync.syncNext(NOW)).as("the same alias").isFalse();

        customer("joe@x.test", Map.of());
        syncAll(NOW);

        assertThat(nlic.licensees.get("c1")).isEqualTo(Map.of("aliases", "[\"joe@x.test\"]"));
    }

    @Test
    void aLockOnACustomerIsNotAFailure() {
        customer(null, Map.of());

        syncWhileLocked("customer");

        assertThat(customerRow()).containsEntry("synced", false).containsEntry("attempts", 0);
        syncAll(NOW);
        assertThat(customerRow()).containsEntry("synced", true);
    }

    // licenses

    @Test
    void aRefundDoesNotWaitForTheLicensee() {
        final InMemoryLicensing refusing = new InMemoryLicensing() {
            @Override
            public void setLicenseeProperty(final Account account, final String number, final String name,
                    final String value) {
                throw new LicensingException(400, "IllegalArgumentException");
            }
        };
        sync = syncWith(refusing);
        customer(null, Map.of());
        buy(GRANT, 3);
        syncAll(NOW);
        ledger.setProperty("s", "c1", "tier", "gold");
        refund("r1", 1);

        syncAll(NOW);

        assertThat(refusing.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
        assertThat(grantRow(GRANT)).containsEntry("dirty", true).containsEntry("attempts", 1)
                .containsEntry("last_error", "400 IllegalArgumentException");
    }

    @Test
    void aRefundOfAnUnrecordedLicenseDoesNotWaitForTheLicensee() {
        customer(null, Map.of());
        buy(GRANT, 1);
        nlic.answersLost = true;
        nlic.failAfter = 3; // the license is created, the answer lost
        syncAll(NOW);
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertThat(unitStates()).isEmpty();
        ledger.customer("s", "P1", "c1", null, Map.of("tier", "gold"));
        refund("r1", null);

        nlic.answersLost = false;
        nlic.failAfter = nlic.calls + 2; // enough to find and deactivate it, not for the licensee
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(grantRow(GRANT)).containsEntry("dirty", true);
    }

    /** NetLicensing goes on with a call that the Gateway has given up, so the license can appear after the refund. */
    @Test
    void aLicenseCreatedAfterItsRefundIsFoundAndDeactivated() {
        final Runnable late = createTimesOut();
        customer(null, Map.of());
        buy(GRANT, 1);
        syncAll(NOW);
        refund("r1", null);
        syncAll(NOW);
        assertThat(grantRow(GRANT)).as("looks again").containsEntry("dirty", true).containsEntry("last_error", null);
        assertThat(nextAttempt()).isEqualTo(NOW.plusSeconds(300));

        late.run();
        syncAll(NOW.plusSeconds(300));

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(nlic.licenses.get("o1-a-1").deactivatedBy).isEqualTo("r1");
        assertThat(grantRow(GRANT)).containsEntry("dirty", false).containsEntry("next_attempt_at", null);
    }

    @Test
    void aLicenseThatNeverAppearsIsLookedForDuringAnHour() {
        createTimesOut();
        customer(null, Map.of());
        buy(GRANT, 1);
        syncAll(NOW);
        refund("r1", null);

        for (int minute = 0; minute < 60; minute += 5) {
            syncAll(NOW.plusSeconds(60L * minute));
            assertThat(grantRow(GRANT)).as("after " + minute + " minutes").containsEntry("dirty", true);
            assertThat(nextAttempt()).isEqualTo(NOW.plusSeconds(60L * minute + 300));
        }
        syncAll(NOW.plusSeconds(3600));

        assertThat(grantRow(GRANT)).containsEntry("dirty", false);
        assertThat(ledger.problems()).isEmpty();
        assertThat(nlic.licenses).isEmpty();
    }

    /** @return lets NetLicensing finish the creation that was given up */
    private Runnable createTimesOut() {
        final AtomicReference<Runnable> late = new AtomicReference<>();
        nlic = new InMemoryLicensing() {
            @Override
            public CreateResult createLicense(final Account account, final String licenseeNumber,
                    final String templateNumber, final String number, final Map<String, String> properties) {
                late.set(() -> super.createLicense(account, licenseeNumber, templateNumber, number, properties));
                throw new LicensingException(0, "Timeout");
            }
        };
        sync = syncWith(nlic);
        return () -> late.get().run();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aLicenseOfAnotherLicenseeIsLeftAlone(final boolean active) {
        nlic.licensees.put("c0", new HashMap<>());
        nlic.createLicense(null, "c0", "E1", "o1-a-1", Map.of());
        nlic.licenses.get("o1-a-1").active = active;
        customer(null, Map.of());
        buy(GRANT, 1);

        syncAll(NOW);
        assertThat(grantRow(GRANT)).containsEntry("last_error", "license belongs to another licensee");
        assertThat(unitStates()).isEmpty();

        refund("r1", null);
        syncAll(NOW);
        assertThat(grantRow(GRANT)).containsEntry("last_error", "license belongs to another licensee");
        assertThat(nlic.licenses.get("o1-a-1").active).isEqualTo(active);
        assertThat(nlic.licenses.get("o1-a-1").deactivatedBy).isNull();
        assertThat(count("change_log")).isZero();
    }

    @Test
    void aLicenseIsTakenOverIfTheCustomerIsNotKnown() {
        nlic.licensees.put("c0", new HashMap<>());
        nlic.createLicense(null, "c0", "E1", "o1-a-1", Map.of());
        ledger.grant(new GrantRequest("s", GRANT, null, "a", null, Map.of(), 1, true));
        refund("r1", null);

        syncAll(NOW);

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(nlic.licenses.get("o1-a-1").deactivatedBy).isEqualTo("r1");
    }

    @Test
    void aDeactivationWhoseAnswerWasLostIsFinishedWhateverIsOwedByThen() {
        customer(null, Map.of());
        buy(GRANT, 3);
        syncAll(NOW);
        refund("r1", 1);
        nlic.answersLost = true;
        nlic.failAfter = nlic.calls;
        syncAll(NOW);
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
        assertThat(changesOf("license.deactivated")).isEmpty();

        buy(GRANT, 4);
        nlic.failAfter = Integer.MAX_VALUE;
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2", "o1-a-4");
        assertThat(unitStates()).containsExactly("1 ACTIVE", "2 ACTIVE", "3 INACTIVE", "4 ACTIVE");
        assertThat(changesOf("license.deactivated")).containsExactly("o1-a-3");
        assertThat(nlic.licenses.get("o1-a-3").deactivatedBy).isEqualTo("r1");
    }

    @Test
    void aTimeVolumeTemplateStartsNow() {
        nlic.timeVolumeTemplates.add("E1");
        customer(null, Map.of());
        buy(GRANT, 1);

        syncAll(NOW);

        assertThat(nlic.licenses.get("o1-a-1").properties).isEqualTo(Map.of("p", "v", "startDate", "now"));
    }

    @Test
    void aStartDateOfTheMappingIsKept() {
        nlic.timeVolumeTemplates.add("E1");
        customer(null, Map.of());
        ledger.grant(new GrantRequest("s", GRANT, "c1", "a", "E1", Map.of("startDate", "2027-01-01T00:00:00Z"), 1,
                true));

        syncAll(NOW);

        assertThat(nlic.licenses.get("o1-a-1").properties).isEqualTo(Map.of("startDate", "2027-01-01T00:00:00Z"));
    }

    @Test
    void aRefundDeactivatesTheHighestUnitWithItsReason() {
        customer(null, Map.of());
        buy(GRANT, 3);
        syncAll(NOW);
        refund("r1", 1);
        syncAll(NOW);
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
        assertThat(nlic.licenses.get("o1-a-3").deactivatedBy).isEqualTo("r1");

        refund(null, null);
        syncAll(NOW);
        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(nlic.licenses.get("o1-a-1").deactivatedBy).isNull();
    }

    @Test
    void anInactiveLicenseIsNeverReplaced() {
        customer(null, Map.of());
        existing("o1-a-2", "r0");
        buy(GRANT, 3);

        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-3");
        assertThat(nlic.licenses).containsOnlyKeys("o1-a-1", "o1-a-2", "o1-a-3");
        assertThat(nlic.licenses.get("o1-a-2").deactivatedBy).isEqualTo("r0");
        assertThat(unitStates()).containsExactly("1 ACTIVE", "2 INACTIVE", "3 ACTIVE");
    }

    @Test
    void aLicenseDeletedInNetLicensingCountsAsInactive() {
        customer(null, Map.of());
        buy(GRANT, 3);
        syncAll(NOW);
        nlic.licenses.remove("o1-a-3");
        refund("r1", 1);

        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
        assertThat(unitStates()).containsExactly("1 ACTIVE", "2 ACTIVE", "3 INACTIVE");
        assertThat(grantRow(GRANT)).containsEntry("dirty", false).containsEntry("last_error", null);
    }

    @Test
    void aLicenseThatIsTakenButCannotBeReadIsAFailure() {
        sync = syncWith(new InMemoryLicensing() {
            @Override
            public CreateResult createLicense(final Account account, final String licenseeNumber,
                    final String templateNumber, final String number, final Map<String, String> properties) {
                return CreateResult.EXISTS;
            }
        });
        customer(null, Map.of());
        buy(GRANT, 1);

        assertThat(sync.syncNext(NOW)).isTrue();

        assertThat(grantRow(GRANT)).containsEntry("last_error", "license exists but was not found");
    }

    // failures

    @Test
    void anOutageDelaysAndThenCompletes() {
        nlic.offline = true;
        customer("jane@x.test", Map.of());
        buy(GRANT, 3);
        refund("r1", 1);
        syncAll(NOW);
        assertThat(nlic.licensees).isEmpty();
        assertThat(nlic.licenses).isEmpty();
        assertThat(nextAttempt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(grantRow(GRANT)).containsEntry("last_error", "Timeout").containsEntry("attempts", 1);

        nlic.offline = false;
        assertThat(sync.syncNext(NOW.plusSeconds(59))).isFalse();
        syncAll(NOW.plusSeconds(60));

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
        assertThat(nlic.licenses).hasSize(2);
    }

    @Test
    void theDelayDoubles() {
        nlic.offline = true;
        customer(null, Map.of());
        buy(GRANT, 1);

        syncAll(NOW);
        syncAll(NOW.plusSeconds(60));

        assertThat(nextAttempt()).isEqualTo(NOW.plusSeconds(180));
    }

    /** With a lost answer, the call took effect but nothing was recorded: as after a crash between the two. */
    @ParameterizedTest
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void aStopAfterAnyCallIsHarmless(final boolean answersLost, final boolean raised) {
        int calls = Integer.MAX_VALUE;
        for (int k = 0; k <= calls; k++) {
            final InMemoryLicensing server = new InMemoryLicensing();
            server.answersLost = answersLost;
            server.failAfter = k;
            sync = syncWith(server);
            final String customer = "c" + k;
            final String number = "o" + k;
            ledger.customer("s", "P1", customer, "jane@x.test", Map.of("tier", "gold"));
            ledger.grant(new GrantRequest("s", number, customer, "a", "E1", Map.of(), 3, true));

            syncAll(NOW);
            // comes while the grant waits for its next attempt, or after it is done
            ledger.revoke(new RevocationRequest("s", number, "a", "r1", 1, Report.ALWAYS, null, null));
            syncAll(NOW);
            final boolean stopped = server.calls > k;
            if (raised) {
                ledger.grant(new GrantRequest("s", number, customer, "a", "E1", Map.of(), 4, true));
            }
            server.failAfter = Integer.MAX_VALUE;
            syncAll(NOW.plusSeconds(3600));

            assertThat(server.licensees).as("after call " + k)
                    .isEqualTo(Map.of(customer, Map.of("tier", "gold", "aliases", ALIASES)));
            assertThat(server.activeLicenses()).as("after call " + k).hasSize(raised ? 3 : 2)
                    .contains(number + "-1", number + "-2");
            assertThat(changesOf("license.created")).as("after call " + k)
                    .filteredOn(license -> license.startsWith(number + "-"))
                    .containsExactlyInAnyOrderElementsOf(server.licenses.keySet());
            assertThat(changesOf("license.deactivated")).as("after call " + k)
                    .filteredOn(license -> license.startsWith(number + "-"))
                    .hasSize(server.licenses.size() - server.activeLicenses().size());
            assertThat(ledger.dueGrants(NOW.plusSeconds(86_400), 1)).as("after call " + k).isEmpty();
            if (!stopped) {
                calls = k;
            }
        }
        assertThat(calls).isGreaterThan(5);
    }

    @Test
    void fiveFailuresNeedAttentionAndSuccessResolves() {
        nlic.offline = true;
        customer(null, Map.of());
        buy(GRANT, 1);
        Instant now = NOW;
        for (int attempt = 1; attempt <= 4; attempt++) {
            syncAll(now);
            now = nextAttempt();
        }
        assertThat(ledger.problems()).isEmpty();

        syncAll(now);
        syncAll(nextAttempt());
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.kind()).isEqualTo("sync");
            assertThat(problem.source()).isEqualTo("s");
            assertThat(problem.reference()).isEqualTo(GRANT);
            assertThat(problem.reason()).isEqualTo("Timeout");
        });
        assertThat(jdbc.sql("SELECT type FROM change_log").query(String.class).list())
                .containsExactly("attention.needed");

        nlic.offline = false;
        syncAll(nextAttempt());
        assertThat(ledger.problems()).isEmpty();
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertThat(grantRow(GRANT)).containsEntry("attempts", 0).containsEntry("last_error", null);
    }

    @Test
    void aSourceThatIsGoneIsReportedAndOthersCarryOn() {
        ledger.customer("gone", "P1", "c1", null, Map.of());
        ledger.grant(new GrantRequest("gone", "o9-a", "c1", "a", "E1", Map.of(), 1, true));
        customer(null, Map.of());
        buy(GRANT, 1);
        syncAll(NOW);
        assertThat(grantRow("o9-a")).containsEntry("last_error", "source not configured");
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");

        for (int attempt = 2; attempt <= 5; attempt++) {
            syncAll(NOW.plusSeconds(3600L * attempt));
        }
        assertThat(ledger.problems()).extracting(Problem::reason).containsExactly("source not configured");
    }

    @Test
    void anUnexpectedErrorIsAFailureLikeAnyOther(final CapturedOutput output) {
        sync = syncWith(new InMemoryLicensing() {
            @Override
            public boolean isTimeVolume(final Account account, final String templateNumber) {
                throw new IllegalArgumentException("bad jane@x.test");
            }
        });
        customer(null, Map.of());
        buy(GRANT, 1);

        assertThat(sync.syncNext(NOW)).isTrue();

        assertThat(grantRow(GRANT)).containsEntry("last_error", "IllegalArgumentException")
                .containsEntry("attempts", 1);
        assertThat(output.getAll()).doesNotContain("jane");
    }

    @Test
    void theStatusOfARefusedCallIsKept() {
        sync = syncWith(new InMemoryLicensing() {
            @Override
            public boolean isTimeVolume(final Account account, final String templateNumber) {
                throw new LicensingException(502, "unknown");
            }
        });
        customer(null, Map.of());
        buy(GRANT, 1);

        assertThat(sync.syncNext(NOW)).isTrue();

        assertThat(grantRow(GRANT)).containsEntry("last_error", "502 unknown");
    }

    @Test
    void waitingForALockIsNotAFailure() {
        customer(null, Map.of());
        buy(GRANT, 1);

        syncWhileLocked("grant_lock");
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertThat(grantRow(GRANT)).containsEntry("dirty", true).containsEntry("attempts", 0)
                .containsEntry("last_error", null).containsEntry("next_attempt_at", null);

        syncAll(NOW);
        assertThat(grantRow(GRANT)).containsEntry("dirty", false);
        assertThat(nlic.licenses).hasSize(1);
    }

    @Test
    void aLockWhileAFailureIsRecordedDoesNotEndTheWorker() {
        nlic.offline = true;
        customer(null, Map.of());
        buy(GRANT, 1);

        syncWhileLocked("license_grant");

        assertThat(grantRow(GRANT)).containsEntry("dirty", true).containsEntry("attempts", 0);
    }

    // the hook

    @Test
    void theHookRunsBeforeEachCall() {
        final AtomicInteger hooks = new AtomicInteger();
        sync.beforeEachCall(() -> assertThat(hooks.getAndIncrement()).as("calls so far").isEqualTo(nlic.calls));
        customer("jane@x.test", Map.of("tier", "gold"));
        ledger.setProperty("s", "c1", "origin", "shop");
        buy(GRANT, 3);
        syncAll(NOW);
        ledger.setProperty("s", "c1", "origin", "web");
        refund("r1", 1);
        syncAll(NOW);

        assertThat(grantRow(GRANT)).containsEntry("last_error", null);
        assertThat(nlic.activeLicenses()).hasSize(2);
        assertThat(hooks).hasValue(nlic.calls);
    }

    @Test
    void aHookThatCancelsLeavesTheGrantDue() {
        final int[] allowed = { 4 };
        sync.beforeEachCall(() -> {
            if (allowed[0]-- == 0) {
                throw new CancellationException();
            }
        });
        customer(null, Map.of());
        buy(GRANT, 3);

        assertThatThrownBy(() -> sync.syncNext(NOW)).isInstanceOf(CancellationException.class);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertThat(unitStates()).containsExactly("1 ACTIVE");
        assertThat(grantRow(GRANT)).containsEntry("dirty", true).containsEntry("attempts", 0)
                .containsEntry("last_error", null).containsEntry("next_attempt_at", null);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void anErrorOfTheHookIsNotAFailedSync(final boolean withGrant) {
        sync.beforeEachCall(() -> {
            throw new DataAccessResourceFailureException("no connection");
        });
        customer(null, Map.of());
        if (withGrant) {
            buy(GRANT, 1);
        }

        assertThatThrownBy(() -> sync.syncNext(NOW)).isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(nlic.calls).isZero();
        assertThat(customerRow()).containsEntry("attempts", 0).containsEntry("last_error", null);
        if (withGrant) {
            assertThat(grantRow(GRANT)).containsEntry("dirty", true).containsEntry("attempts", 0)
                    .containsEntry("last_error", null).containsEntry("next_attempt_at", null);
        }
    }

    @Test
    void aLockInTheWayOfTheHookIsNotAFailure() {
        sync.beforeEachCall(() -> {
            throw new CannotAcquireLockException("locked");
        });
        customer(null, Map.of());
        buy(GRANT, 1);

        assertThat(sync.syncNext(NOW)).as("the caller pauses before it tries again").isFalse();

        assertThat(grantRow(GRANT)).containsEntry("dirty", true).containsEntry("attempts", 0);
    }

    // large grants

    @Test
    void aLargeGrantLetsOthersGoFirstAfter25Licenses() {
        customer(null, Map.of());
        buy("o1-a", 60);
        buy("o2-a", 1);

        assertThat(sync.syncNext(NOW)).isTrue();
        assertThat(nlic.activeLicenses()).hasSize(25).doesNotContain("o2-a-1");
        assertThat(grantRow("o1-a")).containsEntry("dirty", true).containsEntry("last_error", null);

        assertThat(sync.syncNext(NOW)).isTrue();
        assertThat(nlic.activeLicenses()).hasSize(26).contains("o2-a-1");

        assertThat(sync.syncNext(NOW)).isTrue();
        assertThat(nlic.activeLicenses()).hasSize(51);
        syncAll(NOW);
        assertThat(nlic.activeLicenses()).hasSize(61);
        assertThat(grantRow("o1-a")).containsEntry("dirty", false).containsEntry("next_attempt_at", null);
    }

    @Test
    void theRestOfALargeGrantIsDueAtOnceHoweverExactTheTimeIs() {
        final Instant exact = Instant.parse("2026-12-25T10:00:00.123456789Z");
        customer(null, Map.of());
        buy(GRANT, 60);

        syncAll(exact);

        assertThat(nlic.activeLicenses()).hasSize(60);
        assertThat(grantRow(GRANT)).containsEntry("dirty", false);
    }

    @Test
    void aGrantOf25LicensesIsDoneAtOnce() {
        customer(null, Map.of());
        buy(GRANT, 25);

        assertThat(sync.syncNext(NOW)).isTrue();

        assertThat(nlic.activeLicenses()).hasSize(25);
        assertThat(grantRow(GRANT)).containsEntry("dirty", false);
    }

    @Test
    void aRefundOfALargeGrantCountsBeforeTheRestIsCreated() {
        customer(null, Map.of());
        buy(GRANT, 60);
        sync.syncNext(NOW);

        refund("r1", null);
        assertThat(sync.syncNext(NOW)).isTrue();

        assertThat(nlic.licenses).hasSize(25);
        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(grantRow(GRANT)).containsEntry("dirty", false);
    }

    @Test
    void aLargeRefundLetsOthersGoFirstToo() {
        customer(null, Map.of());
        buy(GRANT, 30);
        syncAll(NOW);
        refund("r1", null);

        assertThat(sync.syncNext(NOW)).isTrue();
        assertThat(nlic.activeLicenses()).hasSize(5);
        syncAll(NOW);
        assertThat(nlic.activeLicenses()).isEmpty();
    }

    @Test
    void failuresBeforeProgressDoNotCountAsOnesInARow() {
        nlic.offline = true;
        customer(null, Map.of());
        buy(GRANT, 30);
        syncAll(NOW);
        assertThat(grantRow(GRANT)).containsEntry("attempts", 1);

        nlic.offline = false;
        assertThat(sync.syncNext(nextAttempt())).isTrue();

        assertThat(grantRow(GRANT)).containsEntry("dirty", true).containsEntry("attempts", 0)
                .containsEntry("last_error", null);
    }

    // buyer data

    @Test
    void logsNoAddress(final CapturedOutput output) {
        final String address = "jane@x.test";
        ledger.customer("s", "P1", address, address, Map.of("mail", address));
        ledger.grant(new GrantRequest("s", address, address, address, "E1", Map.of(), 2, true));
        syncAll(NOW);
        ledger.revoke(new RevocationRequest("s", address, address, "asked by " + address, 1, Report.ALWAYS, null,
                null));
        nlic.offline = true;
        for (int attempt = 0; attempt < 5; attempt++) {
            syncAll(NOW.plusSeconds(3600L * attempt));
        }
        nlic.offline = false;
        syncAll(NOW.plusSeconds(86_400));

        assertThat(output.getAll()).contains("license.create", "license.deactivate", "sync failed")
                .doesNotContain("jane");
        assertThat(ledger.findCustomer("s", address).orElseThrow().toString()).doesNotContain("jane");
    }

    private GrantSync syncWith(final Licensing licensing) {
        return new GrantSync(ledger, licensing,
                new Accounts(new GatewayProperties(new GatewayProperties.Netlicensing("http://nlic", "key"), null,
                        Map.of("s", new GatewayProperties.Source("secret", "P1", "", List.of(), false, null, null)),
                        null)));
    }

    /** As the worker does. */
    private void syncAll(final Instant now) {
        int rounds = 0;
        while (sync.syncNext(now)) {
            assertThat(++rounds).as("rounds").isLessThan(10);
        }
    }

    private void customer(final String alias, final Map<String, String> properties) {
        ledger.customer("s", "P1", "c1", alias, properties);
    }

    private void buy(final String number, final int bought) {
        ledger.grant(new GrantRequest("s", number, "c1", "a", "E1", Map.of("p", "v"), bought, true));
    }

    private void refund(final String reason, final Integer units) {
        ledger.revoke(new RevocationRequest("s", GRANT, "a", reason, units, Report.ALWAYS, null, null));
    }

    /** A license NetLicensing has had before, deactivated since. */
    private void existing(final String number, final String deactivatedBy) {
        nlic.licensees.put("c1", new HashMap<>());
        nlic.createLicense(null, "c1", "E1", number, Map.of());
        nlic.deactivateLicense(null, number, deactivatedBy);
    }

    /** Syncs once while another transaction holds a lock on all rows of the table. */
    private void syncWhileLocked(final String table) {
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status -> {
            jdbc.sql("SELECT source FROM " + table + " FOR UPDATE").query(String.class).single();
            // on another thread, as this one is part of the transaction
            assertThat(CompletableFuture.supplyAsync(() -> sync.syncNext(NOW)).join())
                    .as("the caller pauses before it tries again").isFalse();
        });
    }

    private Map<String, Object> grantRow(final String number) {
        return jdbc.sql("SELECT dirty, attempts, last_error, next_attempt_at FROM license_grant WHERE number = ?")
                .param(number).query().singleRow();
    }

    private Instant nextAttempt() {
        return jdbc.sql("SELECT next_attempt_at FROM license_grant").query(OffsetDateTime.class).single().toInstant();
    }

    private Instant nextCustomerAttempt() {
        return jdbc.sql("SELECT next_attempt_at FROM customer").query(OffsetDateTime.class).single().toInstant();
    }

    private Map<String, Object> customerRow() {
        return jdbc.sql("SELECT * FROM customer WHERE number = 'c1'").query().singleRow();
    }

    /** The licenses that changes of this type are about. */
    private List<String> changesOf(final String type) {
        return jdbc.sql("SELECT license FROM change_log WHERE type = ? ORDER BY seq").param(type)
                .query(String.class).list();
    }

    private List<String> unitStates() {
        return jdbc.sql("SELECT n || ' ' || state FROM license_unit ORDER BY n").query(String.class).list();
    }

    private int count(final String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }
}
