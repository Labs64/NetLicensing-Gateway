package com.labs64.netlicensing.gateway.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.labs64.netlicensing.gateway.ledger.RevocationRequest.Report;

import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
abstract class LedgerTest {

    private static final String GRANT = "o1-a";

    private DataSource dataSource;
    private JdbcClient jdbc;
    private Ledger ledger;

    abstract DataSource database();

    @BeforeEach
    void open() {
        dataSource = database();
        jdbc = JdbcClient.create(dataSource);
        ledger = new Ledger(dataSource);
    }

    // what is owed

    @Test
    void owedIsBoughtMinusRevoked() {
        buy(3);
        refund("r1", 1);
        refund("r2", 1);
        assertThat(ledger.owed(grant())).isEqualTo(1);

        refund("r1", 1);
        assertThat(ledger.owed(grant())).isEqualTo(1);
        assertThat(ledger.problems()).isEmpty();

        refund("chargeback", null);
        assertThat(ledger.owed(grant())).isZero();
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void revokingMoreThanWasBoughtOwesNothingAndIsReported() {
        buy(3);
        refund("r1", 5);

        assertThat(ledger.owed(grant())).isZero();
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.source()).isEqualTo("s");
            assertThat(problem.reference()).isEqualTo(GRANT);
            assertThat(problem.reason()).isEqualTo("refund exceeds purchase");
        });

        buy(5);
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void theExcessIsReportedWhateverComesFirst() {
        refund("r1", 5);
        assertThat(ledger.problems()).isEmpty();

        buy(3);
        assertThat(ledger.problems()).hasSize(1);
    }

    @Test
    void aRevocationMayComeFirst() {
        refund("r1", 1);
        buy(3);

        assertThat(ledger.owed(grant())).isEqualTo(2);
    }

    @Test
    void aRefundWrittenWhileItsOrderIsSyncedIsNotForgotten() throws Exception {
        overlapping(() -> refund("r1", 1), () -> {
            buy(3);
            final Grant grant = grant();
            for (int n = 1; n <= 3; n++) {
                ledger.unitCreated(grant, n);
            }
            ledger.synced(grant, Instant.now());
        });

        assertThat(due()).hasSize(1);
        assertThat(ledger.owed(grant())).isEqualTo(2);
    }

    @Test
    void anOrderWrittenWhileItsRefundArrivesIsReduced() throws Exception {
        overlapping(() -> buy(3), () -> refund("r1", 1));

        assertThat(due()).hasSize(1);
        assertThat(ledger.owed(grant())).isEqualTo(2);
    }

    @Test
    void theExcessIsReportedWhenTheRefundOverlapsItsOrder() throws Exception {
        overlapping(() -> refund("r1", 5), () -> buy(3));

        assertThat(ledger.problems()).hasSize(1);
    }

    @Test
    void theExcessIsReportedWhenTheOrderOverlapsItsRefund() throws Exception {
        overlapping(() -> buy(3), () -> refund("r1", 5));

        assertThat(ledger.problems()).hasSize(1);
    }

    @Test
    void aRevocationIsForOneGrantOfOneSource() {
        buy(3);
        ledger.revoke(new RevocationRequest("s", "o2-a", "a", "r1", 1, Report.ALWAYS, null, null));
        ledger.revoke(new RevocationRequest("other", GRANT, "a", "r1", 1, Report.ALWAYS, null, null));

        assertThat(ledger.owed(grant())).isEqualTo(3);
    }

    @Test
    void theSameRevocationKeepsTheLargerNumber() {
        buy(5);
        refund("r1", 2);
        refund("r1", 1);
        assertThat(ledger.owed(grant())).isEqualTo(3);
        refund("r1", 3);
        assertThat(ledger.owed(grant())).isEqualTo(2);
        refund("r1", null);
        refund("r1", 1);
        assertThat(ledger.owed(grant())).isZero();
    }

    @Test
    void aRevocationIsStoredAsRequested() {
        ledger.revoke(new RevocationRequest("s", GRANT, "a", null, null, Report.GROUP, "e1@3", "e1"));

        assertThat(jdbc.sql("SELECT product, reason, units, report, match_group, event_id FROM revocation").query()
                .singleRow())
                .containsEntry("product", "a").containsEntry("reason", "").containsEntry("units", null)
                .containsEntry("report", "GROUP").containsEntry("match_group", "e1@3").containsEntry("event_id", "e1");
    }

    // grants

    @Test
    void aGrantIsReadAsRequested() {
        buy(3);

        final Grant grant = grant();
        assertThat(grant).usingRecursiveComparison().ignoringFields("id").isEqualTo(new Grant(0, "s", GRANT, "c1",
                "a", "E1", Map.of("p", "v"), 3, true, 0));
        assertThat(grant.license(2)).isEqualTo("o1-a-2");
    }

    @Test
    void aGrantWithoutAQuantityHasOneLicenseOfThatNumber() {
        ledger.grant(new GrantRequest("s", GRANT, "c1", "a", "E1", Map.of(), 1, false));
        assertThat(grant().license(1)).isEqualTo(GRANT);

        // units 2 and 3 would all be called o1-a
        buy(3);
        assertThat(grant().bought()).isEqualTo(1);
    }

    @Test
    void aSecondGrantKeepsTheLargerQuantity() {
        buy(3);
        settle();

        buy(2);
        assertThat(due()).isEmpty();
        assertThat(jdbc.sql("SELECT bought FROM license_grant").query(Integer.class).single()).isEqualTo(3);

        buy(3);
        assertThat(due()).isEmpty();

        buy(5);
        assertThat(grant().bought()).isEqualTo(5);
        assertThat(ledger.owed(grant())).isEqualTo(5);
    }

    @Test
    void aNumberThatAnotherCustomerBoughtIsReportedAndStaysWithTheFirst(final CapturedOutput output) {
        buy(1);
        settle();

        ledger.grant(new GrantRequest("s", GRANT, "c2", "b", "E2", Map.of(), 3, true));

        assertThat(due()).isEmpty();
        assertThat(jdbc.sql("SELECT customer_number, product, template, bought FROM license_grant").query()
                .singleRow()).containsEntry("customer_number", "c1").containsEntry("product", "a")
                .containsEntry("template", "E1").containsEntry("bought", 1);
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.kind()).isEqualTo("sync");
            assertThat(problem.reference()).isEqualTo(GRANT);
            assertThat(problem.reason()).isEqualTo("license belongs to another licensee");
        });
        assertThat(output.getAll()).contains("license belongs to another licensee");

        buy(2);
        assertThat(grant().bought()).as("the first customer can still buy more").isEqualTo(2);
        assertThat(ledger.problems()).as("still open").hasSize(1);
    }

    @Test
    void onlyANewRevocationMakesAGrantDue() {
        buy(3);
        settle();

        refund("r1", 1);
        assertThat(due()).hasSize(1);
        settle();

        refund("r1", 1);
        assertThat(due()).isEmpty();
    }

    @Test
    void anEventIsKnownByItsGrantsAndRevocations() {
        final LedgerWriter writer = ledger.forEvent(7);
        writer.grant(purchase(3));
        writer.revoke(refundRequest("r1", 1));
        writer.revoke(new RevocationRequest("s", "o2-a", "a", "r1", 1, Report.ALWAYS, null, null));

        assertThat(jdbc.sql("SELECT event_row || ':' || source || ':' || grant_number FROM event_grant ORDER BY 1")
                .query(String.class).list()).containsExactly("7:s:o1-a", "7:s:o2-a");
        assertThat(ledger.owed(grant())).isEqualTo(2);
    }

    @Test
    void theWriterOfAnEventDoesAllTheLedgerDoes() {
        final LedgerWriter writer = ledger.forEvent(7);
        writer.customer("s", "P1", "c1", null, Map.of());
        writer.setProperty("s", "c1", "tier", "gold");

        assertThat(customer("set_properties")).isEqualTo("{\"tier\":\"gold\"}");
        assertThat(writer.link("s", "c1", "crm", "77")).isTrue();
        assertThat(writer.claim("s", "k", "o1")).isTrue();
        assertThat(writer.claim("s", "k", "o2")).isFalse();
    }

    @Test
    void anEventThatFailsLeavesNothingBehind() {
        final TransactionTemplate caller = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        assertThatThrownBy(() -> caller.executeWithoutResult(status -> {
            final LedgerWriter writer = ledger.forEvent(7);
            writer.customer("s", "P1", "c1", null, Map.of());
            writer.link("s", "c1", "crm", "77");
            writer.claim("s", "k", "o1");
            writer.grant(purchase(3));
            writer.revoke(refundRequest("r1", 5));
            throw new IllegalStateException("unmapped product");
        })).hasMessage("unmapped product");

        for (final String table : List.of("customer", "customer_link", "claim", "license_grant", "grant_lock",
                "revocation", "event_grant", "problem")) {
            assertThat(count(table)).as(table).isZero();
        }
    }

    // claims

    @Test
    void aClaimBelongsToTheFirst() {
        assertThat(ledger.claim("s", "k", "o1")).isTrue();
        assertThat(ledger.claim("s", "k", "o1")).isTrue();
        assertThat(ledger.claim("s", "k", "o2")).isFalse();
        assertThat(ledger.claim("other", "k", "o2")).isTrue();
    }

    @Test
    void ofManyClaimsAtOnceOneWins() throws Exception {
        assertThat(atOnce(8, n -> ledger.claim("s", "k", "o" + n))).containsOnlyOnce(true);
    }

    // customers

    @Test
    void aCustomerKeepsItsPropertiesAndGetsMissingOnes() {
        ledger.customer("s", "P1", "c1", "jane@x.test", Map.of("a", "1"));
        ledger.customer("s", "P1", "c1", null, Map.of("a", "2", "b", "2"));

        assertThat(customer("product_number")).isEqualTo("P1");
        assertThat(customer("alias")).isEqualTo("jane@x.test");
        assertThat(customer("properties")).isEqualTo("{\"a\":\"1\",\"b\":\"2\"}");

        ledger.setProperty("s", "c1", "a", "3");
        ledger.setProperty("s", "c1", "a", "4");
        assertThat(customer("properties")).isEqualTo("{\"a\":\"1\",\"b\":\"2\"}");
        assertThat(customer("set_properties")).isEqualTo("{\"a\":\"4\"}");
    }

    @Test
    void theAliasIsNotStoredAgainOnceTheLicenseeExists() {
        ledger.customer("s", "P1", "c1", "jane@x.test", Map.of("a", "1"));
        customerIsSynced();

        ledger.customer("s", "P1", "c1", "jane@x.test", Map.of("a", "1"));

        assertThat(customer("alias")).isNull();
        assertThat(customer("synced")).isEqualTo(true);
    }

    @Test
    void theAliasIsNotStoredAgainAfterAPropertyChanged() {
        ledger.customer("s", "P1", "c1", "jane@x.test", Map.of("a", "1"));
        ledger.licenseeExists(known());
        assertThat(customer("alias")).isNull();
        assertThat(customer("synced")).isEqualTo(false);

        ledger.customerSynced(known());
        ledger.setProperty("s", "c1", "a", "2");
        ledger.customer("s", "P1", "c1", "jane@x.test", Map.of("b", "1"));

        assertThat(customer("alias")).isNull();
        assertThat(customer("synced")).isEqualTo(false);
    }

    @Test
    void aCustomerIsReadAsRecorded() {
        ledger.customer("s", "P1", "c1", "jane@x.test", Map.of("a", "1"));
        ledger.setProperty("s", "c1", "b", "2");

        assertThat(known()).isEqualTo(new Customer("s", "c1", "P1", "jane@x.test", Map.of("a", "1"),
                Map.of("b", "2"), false, false, 0));
        assertThat(ledger.findCustomer("other", "c1")).isEmpty();
    }

    @Test
    void aCustomerIsSyncedOnlyWithThePropertiesThatWereSent() {
        ledger.customer("s", "P1", "c1", null, Map.of("a", "1", "b", "1"));
        ledger.setProperty("s", "c1", "c", "1");
        final Customer first = known();
        ledger.setProperty("s", "c1", "c", "2");
        ledger.customerSynced(first);
        assertThat(customer("synced")).isEqualTo(false);

        final Customer second = known();
        ledger.customer("s", "P1", "c1", null, Map.of("d", "1"));
        ledger.customerSynced(second);
        assertThat(customer("synced")).isEqualTo(false);

        ledger.customerSynced(known());
        assertThat(customer("synced")).isEqualTo(true);
    }

    @Test
    void aPropertyMayComeBeforeItsCustomer() {
        ledger.setProperty("s", "c1", "a", "1");
        ledger.customer("s", "P1", "c1", "jane@x.test", Map.of());

        assertThat(customer("product_number")).isEqualTo("P1");
        assertThat(customer("alias")).isEqualTo("jane@x.test");
        assertThat(customer("set_properties")).isEqualTo("{\"a\":\"1\"}");
    }

    @Test
    void onlyAChangedPropertyMakesTheGrantsOfTheCustomerDue() {
        ledger.customer("s", "P1", "c1", null, Map.of("a", "1"));
        ledger.setProperty("s", "c1", "a", "1");
        buy(1);
        customerIsSynced();
        settle();

        ledger.setProperty("s", "c1", "a", "1");
        ledger.setProperty("s", "c2", "a", "2");
        assertThat(due()).isEmpty();

        ledger.setProperty("s", "c1", "a", "2");
        assertThat(due()).hasSize(1);
        assertThat(customer("synced")).isEqualTo(false);
    }

    // links

    @Test
    void aClashingLinkIsReportedAndNotStored() {
        assertThat(ledger.link("s", "c1", "crm", "77")).isTrue();
        assertThat(ledger.link("s", "c2", "crm", "78")).isTrue();

        assertThat(ledger.link("s", "c2", "crm", "77")).isFalse();

        assertThat(links()).containsExactly("c1:crm:77", "c2:crm:78");
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.reference()).isEqualTo("c2");
            assertThat(problem.reason()).isEqualTo("link belongs to another customer");
        });
        assertThat(changes()).singleElement().satisfies(change -> assertThat(change)
                .containsEntry("type", "attention.needed").doesNotContainValue("77"));

        assertThat(ledger.link("s", "c2", "crm", "79")).isTrue();
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void aNewLinkReplacesTheOld() {
        ledger.link("s", "c1", "crm", "77");
        assertThat(ledger.link("s", "c1", "crm", "78")).isTrue();
        assertThat(ledger.link("s", "c1", "crm", "78")).isTrue();
        assertThat(ledger.link("s", "c1", "erp", "77")).isTrue();
        assertThat(ledger.link("s", "c2", "crm", "77")).isTrue();
        assertThat(ledger.link("other", "c9", "crm", "78")).isTrue();

        assertThat(links()).containsExactly("c1:crm:78", "c1:erp:77", "c2:crm:77", "c9:crm:78");
    }

    @Test
    void ofManyLinksToOneIdAtOnceOneWins() throws Exception {
        assertThat(atOnce(8, n -> ledger.link("s", "c" + n, "crm", "77"))).containsOnlyOnce(true);
        assertThat(links()).hasSize(1);
        assertThat(ledger.problems()).hasSize(7);
    }

    // units

    @Test
    void creatingAUnitRecordsOneChange() {
        ledger.customer("s", "P1", "c1", "jane@x.test", Map.of());
        ledger.link("s", "c1", "crm", "77");
        ledger.link("s", "c2", "crm", "78");
        buy(3);

        ledger.unitCreated(grant(), 1);
        ledger.unitCreated(grant(), 1);

        assertThat(ledger.units(grant())).isEqualTo(Map.of(1, UnitState.ACTIVE));
        assertThat(changes()).singleElement().satisfies(change -> {
            assertThat(change).containsOnlyKeys("id", "type", "version", "at", "source", "customer", "customerIds",
                    "license", "product", "template");
            assertThat(change).containsEntry("type", "license.created").containsEntry("version", 1)
                    .containsEntry("source", "s").containsEntry("customer", "c1")
                    .containsEntry("customerIds", Map.of("crm", "77")).containsEntry("license", "o1-a-1")
                    .containsEntry("product", "a").containsEntry("template", "E1");
            assertThat(change.toString()).doesNotContain("jane");
            assertThat(Instant.parse((String) change.get("at"))).isBetween(Instant.now().minusSeconds(60),
                    Instant.now());
        });
        assertThat(jdbc.sql("SELECT id || ' ' || type || ' ' || license FROM change_log").query(String.class).single())
                .isEqualTo(changes().getFirst().get("id") + " license.created o1-a-1");
    }

    @Test
    void deactivatingAUnitRecordsOneChangeAndIsFinal() {
        buy(1);
        final Grant grant = grant();
        ledger.unitDeactivated(grant, 1, "r1");
        assertThat(changes()).as("a unit that was never created").isEmpty();

        ledger.unitCreated(grant, 1);
        ledger.unitDeactivated(grant, 1, "r1");
        ledger.unitDeactivated(grant, 1, "r2");
        ledger.unitCreated(grant, 1);

        assertThat(ledger.units(grant)).isEqualTo(Map.of(1, UnitState.INACTIVE));
        assertThat(changes()).extracting(change -> change.get("type"))
                .containsExactly("license.created", "license.deactivated");
        assertThat(changes().getLast()).containsEntry("reason", "r1").containsEntry("license", "o1-a-1")
                .containsEntry("customerIds", Map.of());
    }

    @Test
    void ofTwoWorkersRecordingOneUnitOneTellsOthers() throws Exception {
        buy(1);
        final Grant grant = grant();

        atOnce(8, n -> {
            ledger.unitCreated(grant, 1);
            return true;
        });
        atOnce(8, n -> {
            ledger.unitDeactivated(grant, 1, "r1");
            return true;
        });

        assertThat(changes()).hasSize(2);
    }

    @Test
    void foundInactiveRaisesTheRevocationOnce() {
        buy(3);
        ledger.unitFoundInactive(grant(), 2, "r1");
        ledger.unitFoundInactive(grant(), 3, "r1");
        assertThat(revokedUnits("r1")).isEqualTo(2);

        ledger.unitFoundInactive(grant(), 3, "r1");
        refund("r1", 1);
        refund("r1", 2);
        assertThat(revokedUnits("r1")).isEqualTo(2);
        assertThat(ledger.owed(grant())).isEqualTo(1);
        assertThat(ledger.units(grant())).isEqualTo(Map.of(2, UnitState.INACTIVE, 3, UnitState.INACTIVE));
        assertThat(changes()).isEmpty();
    }

    @Test
    void foundInactiveWithoutAReasonIsCalledInactive() {
        buy(3);
        ledger.unitFoundInactive(grant(), 1, null);
        ledger.unitFoundInactive(grant(), 2, " ");

        assertThat(revokedUnits("inactive")).isEqualTo(2);
    }

    @Test
    void foundInactiveDoesNotRevokeAgainWhatARefundAlreadyRevoked() {
        buy(3);
        refund("r1", 2);
        refund("all", null);
        ledger.unitCreated(grant(), 1);
        ledger.unitFoundInactive(grant(), 1, "r1");
        ledger.unitFoundInactive(grant(), 3, "all");

        assertThat(revokedUnits("r1")).isEqualTo(2);
        assertThat(revokedUnits("all")).isNull();
        assertThat(ledger.units(grant())).containsEntry(1, UnitState.INACTIVE);
        assertThat(changes()).hasSize(1);
    }

    @Test
    void unitsFoundInactiveAtOnceAllCount() throws Exception {
        buy(8);
        final Grant grant = grant();

        atOnce(8, n -> {
            ledger.unitFoundInactive(grant, n, "r1");
            return true;
        });

        assertThat(revokedUnits("r1")).isEqualTo(8);
    }

    @Test
    void aRefundAndUnitsFoundInactiveAtOnceDoNotBlockEachOther() throws Exception {
        for (int round = 1; round <= 20; round++) {
            final String reason = "r" + round;
            final String number = "o" + round;
            ledger.grant(new GrantRequest("s", number, "c1", "a", "E1", Map.of(), 8, true));
            final Grant grant = ledger.dueGrants(Instant.now(), 100).getLast();

            atOnce(8, n -> {
                if (n % 2 == 0) {
                    ledger.unitFoundInactive(grant, n, reason);
                } else {
                    ledger.revoke(new RevocationRequest("s", number, "a", reason, 1, Report.ALWAYS, null, null));
                }
                return true;
            });

            assertThat(revokedUnits(reason)).isEqualTo(4);
        }
    }

    @Test
    void theReasonIsTheFirstRevocationNotUsedUp() {
        buy(5);
        assertThat(ledger.reasonFor(grant())).isEmpty();
        for (int n = 1; n <= 5; n++) {
            ledger.unitCreated(grant(), n);
        }
        refund("r1", 2);
        refund(null, 1);
        refund("r3", null);

        final List<String> reasons = new ArrayList<>();
        for (int n = 5; n >= 1; n--) {
            final String reason = ledger.reasonFor(grant());
            reasons.add(reason);
            ledger.unitDeactivated(grant(), n, reason);
        }

        assertThat(reasons).containsExactly("r1", "r1", "", "r3", "r3");
        assertThat(changes().get(7)).as("no reason").doesNotContainKey("reason");
    }

    @Test
    void unitsNeverCreatedUseUpTheEarliestRevocations() {
        buy(3);
        refund("r1", 1);
        ledger.unitCreated(grant(), 1);
        ledger.unitCreated(grant(), 2);
        refund("r2", 1);

        assertThat(ledger.reasonFor(grant())).isEqualTo("r2");
    }

    @Test
    void unitsNeverCreatedUseUpAPartOfARevocation() {
        buy(4);
        refund("r1", 2);
        ledger.unitCreated(grant(), 1);
        ledger.unitCreated(grant(), 2);
        ledger.unitCreated(grant(), 3);

        assertThat(ledger.reasonFor(grant())).isEqualTo("r1");
        ledger.unitDeactivated(grant(), 3, "r1");
        refund("r2", null);
        assertThat(ledger.reasonFor(grant())).isEqualTo("r2");
    }

    @Test
    void aUnitBeingDeactivatedKeepsItsReasonAndCountsAsUsed() {
        buy(3);
        final Grant grant = grant();
        for (int n = 1; n <= 3; n++) {
            ledger.unitCreated(grant, n);
        }
        refund("r1", 1);
        assertThat(ledger.unitDeactivating(grant, 3)).isEqualTo("r1");
        assertThat(ledger.units(grant)).containsEntry(3, UnitState.DEACTIVATING);
        assertThat(changes()).hasSize(3);

        refund("r2", 1);
        assertThat(ledger.reasonFor(grant)).isEqualTo("r2");
        assertThat(ledger.unitDeactivating(grant, 3)).isEqualTo("r1");

        ledger.unitDeactivated(grant, 3, "r1");
        ledger.unitDeactivated(grant, 3, "r1");
        assertThat(ledger.units(grant)).containsEntry(3, UnitState.INACTIVE);
        assertThat(changes()).hasSize(4);
        assertThat(changes().getLast()).containsEntry("reason", "r1");
    }

    @Test
    void aGrantWithAUnitBeingDeactivatedStaysDue() {
        buy(2);
        final Grant grant = grant();
        ledger.unitCreated(grant, 1);
        ledger.unitCreated(grant, 2);
        refund("r1", 1);
        ledger.unitDeactivating(grant, 2);

        ledger.synced(grant, Instant.now());
        assertThat(due()).hasSize(1);

        ledger.unitDeactivated(grant, 2, "r1");
        ledger.synced(grant, Instant.now());
        assertThat(due()).isEmpty();
    }

    // when a grant is due

    @Test
    void aSyncedGrantIsNotDue() {
        buy(1);
        ledger.unitCreated(grant(), 1);
        ledger.syncFailed(grant(), "Timeout", Instant.EPOCH);

        ledger.synced(grant(), Instant.now());

        assertThat(due()).isEmpty();
        assertThat(jdbc.sql("SELECT attempts, last_error, next_attempt_at FROM license_grant").query().singleRow())
                .containsEntry("attempts", 0).containsEntry("last_error", null)
                .containsEntry("next_attempt_at", null);
    }

    @Test
    void aGrantStaysDueWhileALicenseMayStillAppear() {
        final Instant now = Instant.now();
        buy(1);
        final Grant grant = grant();
        ledger.unitCreating(grant, now.plusSeconds(600));
        refund("r1", null);

        ledger.synced(grant, now);
        assertThat(ledger.dueGrants(now.plusSeconds(299), 1)).isEmpty();
        assertThat(ledger.dueGrants(now.plusSeconds(300), 1)).hasSize(1);

        ledger.synced(grant, now.plusSeconds(600));
        assertThat(ledger.dueGrants(now.plusSeconds(86_400), 1)).isEmpty();
    }

    @Test
    void aLicenseThatAnotherWorkerHasRecordedCannotAppearAnyMore() {
        buy(2);
        final Grant grant = grant();
        ledger.unitCreated(grant, 1);
        ledger.unitFoundInactive(grant, 2, "r1");

        ledger.unitCreating(grant, Instant.now().plusSeconds(600));
        ledger.unitCreated(grant, 1);
        ledger.synced(grant, Instant.now());
        assertThat(ledger.dueGrants(Instant.now().plusSeconds(86_400), 1)).isEmpty();

        ledger.unitCreating(grant, Instant.now().plusSeconds(600));
        ledger.unitFoundInactive(grant, 2, "r1");
        ledger.synced(grant, Instant.now());
        assertThat(ledger.dueGrants(Instant.now().plusSeconds(86_400), 1)).isEmpty();
    }

    @Test
    void aRefundDuringASyncIsNotForgotten() {
        buy(1);
        final Grant grant = grant();
        ledger.unitCreated(grant, 1);
        refund("r1", 1);

        ledger.synced(grant, Instant.now());
        assertThat(due()).hasSize(1);

        ledger.unitDeactivated(grant, 1, "r1");
        ledger.synced(grant, Instant.now());
        assertThat(due()).isEmpty();
    }

    @Test
    void aPropertyChangedDuringASyncIsNotForgotten() {
        ledger.customer("s", "P1", "c1", null, Map.of("a", "1"));
        buy(1);
        customerIsSynced();
        final Grant grant = grant();
        ledger.unitCreated(grant, 1);
        ledger.setProperty("s", "c1", "a", "2");

        ledger.synced(grant, Instant.now());
        assertThat(due()).hasSize(1);

        customerIsSynced();
        ledger.synced(grant, Instant.now());
        assertThat(due()).isEmpty();
    }

    @Test
    void aPropertyWrittenWhileASyncEndsIsNotForgotten() throws Exception {
        ledger.customer("s", "P1", "c1", null, Map.of("a", "1"));
        buy(1);
        customerIsSynced();
        final Grant grant = grant();
        ledger.unitCreated(grant, 1);

        overlapping(() -> ledger.setProperty("s", "c1", "a", "2"), () -> ledger.synced(grant, Instant.now()));

        assertThat(due()).hasSize(1);
    }

    @Test
    void aPurchaseDuringASyncIsNotForgotten() {
        buy(1);
        final Grant grant = grant();
        ledger.unitCreated(grant, 1);
        buy(2);

        ledger.synced(grant, Instant.now());

        assertThat(due()).hasSize(1);
    }

    @Test
    void aGrantWithNoUnitLeftToCreateIsSynced() {
        buy(2);
        ledger.unitCreated(grant(), 1);
        ledger.unitCreated(grant(), 2);
        ledger.unitDeactivated(grant(), 2, "gone");

        ledger.synced(grant(), Instant.now());

        assertThat(due()).isEmpty();
    }

    @Test
    void aFailedSyncIsDueAgainAtItsTime() {
        final Instant now = Instant.parse("2026-12-25T10:00:00Z");
        buy(1);

        ledger.syncFailed(grant(), "Timeout", now);
        assertThat(ledger.dueGrants(now.minusSeconds(1), 10)).isEmpty();
        assertThat(ledger.dueGrants(now, 10)).singleElement()
                .satisfies(grant -> assertThat(grant.attempts()).isEqualTo(1));
        assertThat(jdbc.sql("SELECT last_error FROM license_grant").query(String.class).single())
                .isEqualTo("Timeout");

        ledger.syncFailed(grant(), "Timeout", now.plusSeconds(3600));
        refund("r1", 1);
        assertThat(ledger.dueGrants(now, 10)).singleElement()
                .satisfies(grant -> assertThat(grant.attempts()).isEqualTo(2));
    }

    @Test
    void theOldestDueGrantsComeFirst() {
        for (final String number : List.of("z", "a", "m")) {
            ledger.grant(new GrantRequest("s", number, "c1", "a", "E1", Map.of(), 1, true));
        }

        assertThat(ledger.dueGrants(Instant.now(), 2)).extracting(Grant::number).containsExactly("z", "a");
    }

    @Test
    void aNewGrantComesBeforeOneThatIsTriedAgain() {
        for (final String number : List.of("late", "early", "new")) {
            ledger.grant(new GrantRequest("s", number, "c1", "a", "E1", Map.of(), 1, true));
        }
        final Instant now = Instant.now();
        final List<Grant> grants = ledger.dueGrants(now, 3);
        ledger.syncFailed(grants.get(0), "Timeout", now.minusSeconds(60));
        ledger.syncFailed(grants.get(1), "Timeout", now.minusSeconds(120));

        assertThat(ledger.dueGrants(now, 3)).extracting(Grant::number).containsExactly("new", "early", "late");
    }

    /** Another worker may have finished the grant while the call that is recorded here was still running. */
    @Test
    void whatIsRecordedLateMakesAGrantDueAgain() {
        buy(3);
        final Grant grant = grant();
        settle();

        ledger.unitCreated(grant, 1);
        assertThat(due()).as("created").hasSize(1);
        settle();
        ledger.unitCreated(grant, 1);
        assertThat(due()).as("known already").isEmpty();

        ledger.unitDeactivating(grant, 1);
        assertThat(due()).as("deactivating").hasSize(1);
        settle();
        ledger.unitDeactivated(grant, 1, "r1");
        assertThat(due()).as("deactivated").hasSize(1);
        settle();

        ledger.unitFoundInactive(grant, 2, "r0");
        assertThat(due()).as("found inactive").hasSize(1);
        settle();
        ledger.unitFoundInactive(grant, 2, "r0");
        assertThat(due()).as("nothing new").isEmpty();
    }

    // when a customer is due

    @Test
    void aCustomerWithAPropertyToSetIsDueEvenIfItWasNeverNamed() {
        ledger.setProperty("s", "c1", "a", "1");

        assertThat(dueCustomers()).containsExactly("c1");
    }

    @Test
    void onlyAnUnsyncedCustomerWithSomethingToSendAndNoDirtyGrantIsDue() {
        ledger.customer("s", "P1", "c1", null, Map.of());
        ledger.link("s", "c2", "crm", "7");
        assertThat(dueCustomers()).containsExactly("c1");

        buy(1);
        assertThat(dueCustomers()).isEmpty();
        settle();
        assertThat(dueCustomers()).containsExactly("c1");

        ledger.customerSynced(known());
        assertThat(dueCustomers()).isEmpty();
    }

    @Test
    void aFailedCustomerIsDueAgainAtItsTimeAndAfterNewOnes() {
        final Instant now = Instant.now();
        ledger.customer("s", "P1", "c1", null, Map.of());
        ledger.customer("s", "P1", "c2", null, Map.of());
        ledger.customerFailed(known(), "Timeout", now);
        assertThat(ledger.dueCustomers(now.minusSeconds(1), 10)).extracting(Customer::number).containsExactly("c2");
        assertThat(ledger.dueCustomers(now, 10)).extracting(Customer::number).containsExactly("c2", "c1");
        assertThat(known().attempts()).isEqualTo(1);
        assertThat(customer("last_error")).isEqualTo("Timeout");

        ledger.customerFailed(known(), "Timeout", now.plusSeconds(3600));
        ledger.setProperty("s", "c1", "a", "1");
        assertThat(dueCustomers()).as("something new to send").contains("c1");

        ledger.customerSynced(known());
        ledger.customerFailed(known(), "Timeout", now);
        assertThat(known().attempts()).isZero();
        assertThat(customer("last_error")).isNull();
    }

    @Test
    void aCustomerWhoseProductBecomesKnownIsTriedAtOnce() {
        final Instant later = Instant.now().plusSeconds(3600);
        buy(1);
        ledger.syncFailed(grant(), "licensee not found", later);
        assertThat(due()).isEmpty();

        ledger.customer("s", "P1", "c1", null, Map.of());
        assertThat(due()).hasSize(1);

        ledger.syncFailed(grant(), "Timeout", later);
        ledger.customer("s", "P1", "c1", null, Map.of());
        assertThat(due()).as("nothing new").isEmpty();
    }

    // problems

    @Test
    void aKnownProblemTakesTheNewReasonWithoutBeingAnnounced() {
        ledger.report(new Problem("k", "event", "s", "e1", "source not configured"), true);
        ledger.report(new Problem("k", "event", "s", "e1", "unmapped product a"), true);

        assertThat(ledger.problems()).extracting(Problem::reason).containsExactly("unmapped product a");
        assertThat(changes()).hasSize(1);
    }

    @Test
    void aProblemIsAnnouncedOnce(final CapturedOutput output) {
        final Problem problem = new Problem("event:s:e1", "event", "s", "e1", "unmapped product");
        ledger.report(problem, true);
        ledger.report(problem, true);

        assertThat(ledger.problems()).containsExactly(problem);
        assertThat(output.getOut().lines().filter(line -> line.contains("ERROR"))).singleElement().asString()
                .contains("kind=event", "reference=e1", "reason=unmapped product");
        assertThat(changes()).singleElement().satisfies(change -> {
            assertThat(change).containsOnlyKeys("id", "type", "version", "at", "source", "reference", "reason");
            assertThat(change).containsEntry("type", "attention.needed").containsEntry("version", 1)
                    .containsEntry("source", "s").containsEntry("reference", "e1")
                    .containsEntry("reason", "unmapped product");
        });

        ledger.resolve(problem.key());
        assertThat(ledger.problems()).isEmpty();
        ledger.report(problem, true);
        assertThat(changes()).hasSize(2);
    }

    @Test
    void aProblemCanBeReportedWithoutTellingOthers(final CapturedOutput output) {
        ledger.report(new Problem("k", "delivery", "s", "jane@x.test", "Timeout"), false);

        assertThat(ledger.problems()).hasSize(1);
        assertThat(changes()).isEmpty();
        assertThat(output.getAll()).contains("kind=delivery").doesNotContain("jane");
    }

    @Test
    void aDismissedProblemStaysQuiet() {
        final Problem problem = new Problem("k", "event", "s", "e1", "x");
        ledger.report(problem, true);
        jdbc.sql("UPDATE problem SET dismissed = TRUE").update();

        ledger.report(problem, true);

        assertThat(ledger.problems()).isEmpty();
        assertThat(changes()).hasSize(1);

        ledger.resolve(problem.key());
        ledger.report(problem, true);
        assertThat(ledger.problems()).as("it was solved and is back").containsExactly(problem);
        assertThat(changes()).hasSize(2);
    }

    @Test
    void aDismissedProblemWithAnotherReasonIsReportedAnew(final CapturedOutput output) {
        ledger.report(new Problem("sync:s:o1", "sync", "s", "o1", "owner of the license is not certain"), true);
        ledger.dismiss(ledger.problemsAbout("o1").getFirst());
        assertThat(ledger.problems()).isEmpty();

        final Problem other = new Problem("sync:s:o1", "sync", "s", "o1", "Timeout");
        ledger.report(other, true);
        ledger.report(other, true);

        assertThat(ledger.problems()).containsExactly(other);
        assertThat(changes()).hasSize(2);
        assertThat(output.getAll().lines().filter(line -> line.contains("ERROR"))).hasSize(2);
    }

    /** The operator has seen the reason of the problem as it was read. */
    @Test
    void onlyTheReasonThatWasSeenIsDismissed() {
        ledger.report(new Problem("sync:s:o1", "sync", "s", "o1", "Timeout"), true);
        final Problem seen = ledger.problems().getFirst();
        final Problem other = new Problem("sync:s:o1", "sync", "s", "o1", "owner of the license is not certain");
        ledger.report(other, true);

        assertThat(ledger.dismiss(seen)).isFalse();
        assertThat(ledger.problems()).containsExactly(other);

        assertThat(ledger.dismiss(other)).isTrue();
        assertThat(ledger.problems()).isEmpty();
        assertThat(ledger.dismiss(other)).as("dismissed already").isFalse();
    }

    // events that cause a problem again after it was dismissed; the worker repeats none of these by itself

    @Test
    void aDismissedClashIsReportedAnewWithTheNextLink(final CapturedOutput output) {
        ledger.link("s", "c1", "crm", "77");
        ledger.link("s", "c1", "erp", "88");
        ledger.link("s", "c2", "crm", "77");
        ledger.dismiss(ledger.problems().getFirst());

        ledger.link("s", "c2", "crm", "77");
        ledger.link("s", "c2", "crm", "77");

        assertThat(ledger.problems()).extracting(Problem::reference).containsExactly("c2");
        assertThat(changes()).as("one before and one after it was dismissed").hasSize(2);
        assertThat(output.getAll().lines().filter(line -> line.contains("ERROR"))).hasSize(2);
    }

    @Test
    void aDismissedExcessIsReportedAnewWithTheNextRefundButNotWithTheSame(final CapturedOutput output) {
        buy(3);
        refund("r1", 5);
        ledger.dismiss(ledger.problems().getFirst());

        refund("r1", 5);
        buy(3);
        assertThat(ledger.problems()).isEmpty();

        refund("r2", 1);
        assertThat(ledger.problems()).extracting(Problem::reason).containsExactly("refund exceeds purchase");
        assertThat(output.getAll().lines().filter(line -> line.contains("ERROR"))).hasSize(2);
    }

    /** Its reference is masked, but whoever knows the real one finds it. */
    @Test
    void aProblemIsFoundByItsRealReference() {
        ledger.report(new Problem("sync:s:a@x.test", "sync", "s", "a@x.test", "r1"), false);
        ledger.report(new Problem("waiting:group:s:a@x.test@m.yaml:3#0", "waiting", "s", "a@x.test", "r2"), false);
        ledger.report(new Problem("link:s:a@x.test:mycrm", "link", "s", "a@x.test", "r3"), false);
        ledger.report(new Problem("sync:s:aa@x.test", "sync", "s", "aa@x.test", "other"), false);
        ledger.report(new Problem("sync:s:a@x.test2", "sync", "s", "a@x.test2", "other"), false);

        assertThat(ledger.problemsAbout("a@x.test")).extracting(Problem::reason)
                .containsExactlyInAnyOrder("r1", "r2", "r3");
        assertThat(ledger.problemsAbout("a@x")).isEmpty();
    }

    // revocations that wait for their purchase

    @Test
    void aRevocationIsReportedWhileItWaitsForItsPurchase() {
        refund("r1", 1);
        refund("r2", 1);
        ledger.reportWaiting();
        assertThat(ledger.problems()).as("not looked up yet").isEmpty();

        lookUpAll();
        ledger.reportWaiting();
        ledger.reportWaiting();

        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.kind()).isEqualTo("waiting");
            assertThat(problem.source()).isEqualTo("s");
            assertThat(problem.reference()).isEqualTo(GRANT);
            assertThat(problem.reason()).isEqualTo("purchase not found");
        });
        assertThat(changes()).as("nobody else is told").isEmpty();

        buy(3);
        ledger.reportWaiting();
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void aGroupIsReportedOnceAndOnlyIfNoneOfItHasAPurchase() {
        revokeInGroup("s", "o1-a", "group 1", "e1");
        revokeInGroup("s", "o1-b", "group 1", "e1");
        revokeInGroup("s", "o2-a", "group 2", "jane@x.test");
        // the same group of another source is another one
        revokeInGroup("t", "o1-a", "group 1", "e1");
        lookUpAll();
        ledger.reportWaiting();
        assertThat(ledger.problems()).extracting(Problem::kind).containsOnly("waiting");
        assertThat(ledger.problems()).extracting(problem -> problem.source() + " " + problem.reference())
                .containsExactlyInAnyOrder("s e1", "s ***", "t e1");

        buy(1);
        ledger.reportWaiting();
        assertThat(ledger.problems()).extracting(problem -> problem.source() + " " + problem.reference())
                .containsExactlyInAnyOrder("s ***", "t e1");
    }

    private void revokeInGroup(final String source, final String number, final String group, final String event) {
        ledger.revoke(new RevocationRequest(source, number, null, "x", null, Report.GROUP, group, event));
    }

    @Test
    void reportingWhatWaitsLeavesOtherProblemsAlone() {
        ledger.revoke(new RevocationRequest("s", GRANT, "a", "x", 1, Report.NEVER, null, null));
        final Problem other = new Problem("k", "sync", "s", GRANT, "Timeout");
        ledger.report(other, false);
        lookUpAll();

        ledger.reportWaiting();

        assertThat(ledger.problems()).containsExactly(other);
    }

    // e-mail addresses

    @Test
    void anAddressInAnyFieldOfAChangeIsMasked() {
        final String address = "jane@x.test";
        ledger.link(address, address, "crm", address);
        ledger.link(address, address, "erp", "77");
        ledger.grant(new GrantRequest(address, address, address, address, address, Map.of(), 1, true));
        ledger.unitCreated(grant(), 1);
        ledger.unitDeactivated(grant(), 1, "asked by " + address);

        assertThat(changes()).hasSize(2).allSatisfy(change -> assertThat(change)
                .containsEntry("source", "***").containsEntry("customer", "***").containsEntry("license", "***")
                .containsEntry("product", "***").containsEntry("template", "***")
                .containsEntry("customerIds", Map.of("erp", "77")));
        assertThat(changes().getLast()).containsEntry("reason", "***");
        // orders the deliveries of one license, so it has to tell licenses apart
        assertThat(jdbc.sql("SELECT DISTINCT license FROM change_log").query(String.class).single())
                .isEqualTo("jane@x.test-1");
    }

    @Test
    void anAddressInAnyFieldOfAProblemIsMasked() {
        final String address = "jane@x.test";
        ledger.report(new Problem("k:" + address, address, address, address, "asked by " + address), true);

        assertThat(jdbc.sql("SELECT kind, source, reference, reason FROM problem").query().singleRow().values())
                .containsOnly("***");
        assertThat(ledger.problems()).containsExactly(new Problem("k:" + address, "***", "***", "***", "***"));
        assertThat(changes()).singleElement().satisfies(change -> assertThat(change)
                .containsEntry("source", "***").containsEntry("reference", "***").containsEntry("reason", "***"));

        ledger.resolve("k:" + address);
        assertThat(ledger.problems()).isEmpty();
    }

    private static GrantRequest purchase(final int bought) {
        return new GrantRequest("s", GRANT, "c1", "a", "E1", Map.of("p", "v"), bought, true);
    }

    private static RevocationRequest refundRequest(final String reason, final Integer units) {
        return new RevocationRequest("s", GRANT, "a", reason, units, Report.ALWAYS, null, null);
    }

    private void buy(final int bought) {
        ledger.grant(purchase(bought));
    }

    private void refund(final String reason, final Integer units) {
        ledger.revoke(refundRequest(reason, units));
    }

    /** As if NetLicensing had none of the licenses. */
    private void lookUpAll() {
        for (Lookup next = nextLookup(); next != null; next = nextLookup()) {
            ledger.lookedUp(next);
        }
    }

    private Lookup nextLookup() {
        return ledger.nextLookup(Instant.now()).orElse(null);
    }

    /** The grant, due or not. */
    private Grant grant() {
        final boolean dirty = jdbc.sql("SELECT dirty FROM license_grant").query(Boolean.class).single();
        assertThat(dirty).as("the grant is dirty").isTrue();
        return ledger.dueGrants(Instant.now().plus(Duration.ofDays(1)), 1).getFirst();
    }

    private List<Grant> due() {
        return ledger.dueGrants(Instant.now(), 10);
    }

    /** As after a sync, without the units. */
    private void settle() {
        jdbc.sql("UPDATE license_grant SET dirty = FALSE").update();
    }

    /** As after the licensee was created. */
    private void customerIsSynced() {
        jdbc.sql("UPDATE customer SET synced = TRUE, licensee_exists = TRUE, alias = NULL").update();
    }

    private Object customer(final String column) {
        return jdbc.sql("SELECT " + column + " FROM customer WHERE source = 's' AND number = 'c1'").query()
                .singleRow().get(column);
    }

    private List<String> dueCustomers() {
        return ledger.dueCustomers(Instant.now(), 10).stream().map(Customer::number).toList();
    }

    private Customer known() {
        return ledger.findCustomer("s", "c1").orElseThrow();
    }

    private Integer revokedUnits(final String reason) {
        return (Integer) jdbc.sql("SELECT units FROM revocation WHERE reason = ?").param(reason).query().singleRow()
                .get("units");
    }

    private List<String> links() {
        return jdbc.sql("SELECT customer_number || ':' || system || ':' || external_id FROM customer_link ORDER BY 1")
                .query(String.class).list();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> changes() {
        final JsonMapper json = JsonMapper.builder().build();
        return jdbc.sql("SELECT fields FROM change_log ORDER BY seq").query(String.class).list().stream()
                .map(fields -> (Map<String, Object>) json.readValue(fields, Map.class)).toList();
    }

    private int count(final String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }

    /** Runs the second while the transaction of the first is open. If it has to wait, it ends after the first. */
    private void overlapping(final Runnable first, final Runnable second) throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            final Future<?> running = new TransactionTemplate(new DataSourceTransactionManager(dataSource))
                    .execute(status -> {
                        first.run();
                        final Future<?> other = pool.submit(second);
                        try {
                            other.get(500, TimeUnit.MILLISECONDS);
                        } catch (final TimeoutException e) {
                            // it waits for this transaction
                        } catch (final InterruptedException | ExecutionException e) {
                            throw new IllegalStateException(e);
                        }
                        return other;
                    });
            running.get();
        }
    }

    private interface Attempt {
        boolean run(int n);
    }

    private static List<Boolean> atOnce(final int threads, final Attempt attempt) throws Exception {
        final CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(threads)) {
            final List<Future<Boolean>> running = new ArrayList<>();
            for (int n = 1; n <= threads; n++) {
                final int number = n;
                final Callable<Boolean> task = () -> {
                    start.await();
                    return attempt.run(number);
                };
                running.add(pool.submit(task));
            }
            start.countDown();
            final List<Boolean> results = new ArrayList<>();
            for (final Future<Boolean> result : running) {
                results.add(result.get());
            }
            return results;
        }
    }
}
