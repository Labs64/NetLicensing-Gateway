package com.labs64.netlicensing.gateway.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.labs64.netlicensing.gateway.config.Accounts;
import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.ledger.GrantRequest;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.RevocationRequest;
import com.labs64.netlicensing.gateway.ledger.RevocationRequest.Report;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;
import com.labs64.netlicensing.gateway.licensing.LicenseState;

import tools.jackson.databind.json.JsonMapper;

/** Licenses that NetLicensing has and the ledger does not know: 3.0 created them, or the ledger was lost. */
@ExtendWith(OutputCaptureExtension.class)
abstract class AdoptionTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
    private static final String GRANT = "o1-a";
    private static final String ANOTHER_LICENSEE = "license belongs to another licensee";

    /** Another key can be one of the same vendor. */
    private static final GatewayProperties.Source OTHER = source("secret", "a=E0", "other key", "http://nlic/");
    private static final Map<String, GatewayProperties.Source> SHARED =
            Map.of("s", source("secret", "a=E0,b=E1", null, null), "t", OTHER);

    private final InMemoryLicensing nlic = new InMemoryLicensing();
    private JdbcClient jdbc;
    private Ledger ledger;
    private GrantSync sync;

    abstract DataSource database();

    @BeforeEach
    void open() {
        final DataSource dataSource = database();
        jdbc = JdbcClient.create(dataSource);
        ledger = new Ledger(dataSource);
        sync = syncWith(nlic);
    }

    // what is found

    @Test
    void aRefundFindsLicensesCreatedBefore() {
        threeOfWhichOneIsRefunded();

        refund("r2", 1);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertThat(nlic.licenses.get("o1-a-2").deactivatedBy).isEqualTo("r2");
        assertThat(nlic.licenses.get("o1-a-3").deactivatedBy).isEqualTo("r1");
        assertThat(units()).containsExactly("1 ACTIVE", "2 INACTIVE", "3 INACTIVE");
        assertThat(changes()).singleElement().satisfies(change -> assertThat(change)
                .containsEntry("type", "license.deactivated").containsEntry("license", "o1-a-2")
                .containsEntry("customer", "c1").containsEntry("product", "a").containsEntry("reason", "r2")
                .doesNotContainKey("template"));
        assertThat(problems()).isEmpty();
        assertThat(sync.adoptNext(NOW)).isFalse();
    }

    @Test
    void theSameRefundAgainChangesNothing() {
        threeOfWhichOneIsRefunded();

        refund("r1", 1);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
        assertThat(changes()).isEmpty();
        assertThat(problems()).isEmpty();
    }

    @Test
    void aChargebackWithoutAProductTakesWhatIsLeft() {
        threeOfWhichOneIsRefunded();

        ledger.revoke(new RevocationRequest("s", GRANT, null, "cb", null, Report.GROUP, "g", "e1"));
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(changes()).hasSize(2).allSatisfy(change -> assertThat(change).containsEntry("customer", "c1")
                .containsEntry("reason", "cb").doesNotContainKey("product"));
        assertThat(problems()).isEmpty();
    }

    @Test
    void theProductComesFromAnyRevocationThatNamesIt() {
        existing("c1", "o1-a-1");
        ledger.revoke(new RevocationRequest("s", GRANT, null, "cb", null, Report.NEVER, null, null));
        refund("r1", 1);

        syncAll(NOW);

        assertThat(changes()).singleElement()
                .satisfies(change -> assertThat(change).containsEntry("product", "a"));
    }

    @ParameterizedTest
    @CsvSource({ "true, 1", "true, ", "false, " })
    void aLicenseWithoutASuffixIsFoundToo(final boolean active, final Integer units) {
        existing("c1", GRANT);
        nlic.licenses.get(GRANT).active = active;

        refund("r1", units);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(nlic.licenses).containsOnlyKeys(GRANT);
        assertThat(units()).containsExactly("1 INACTIVE");
        assertThat(changes()).hasSize(active ? 1 : 0);
        assertThat(problems()).isEmpty();
    }

    /** Without quantities, both are orders of their own. */
    @ParameterizedTest
    @CsvSource({ "true, true", "true, false", "false, true" })
    void aNumberFoundWithAndWithoutASuffixIsNotTaken(final boolean active, final boolean suffixedActive) {
        existing("c1", GRANT, "o1-a-1");
        nlic.licenses.get(GRANT).active = active;
        nlic.licenses.get("o1-a-1").active = suffixedActive;
        final var before = nlic.activeLicenses();

        refund("r1", null);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).isEqualTo(before);
        assertNotAdopted();
    }

    @Test
    void anInactiveLicenseWithoutAReasonCountsAsRevoked() {
        existing("c1", "o1-a-1", "o1-a-2", "o1-a-3");
        nlic.licenses.get("o1-a-1").active = false;

        refund("r1", 1);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-2");
        assertThat(jdbc.sql("SELECT units FROM revocation WHERE reason = 'inactive'").query(Integer.class).single())
                .isEqualTo(1);
    }

    @Test
    void aRefundOfMoreThanIsFoundIsReported() {
        existing("c1", "o1-a-1", "o1-a-2");

        refund("r1", 3);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(problems()).containsExactly("o1-a: refund exceeds purchase");
    }

    @Test
    void theLookupEndsAfter1000() {
        final AtomicInteger lookups = new AtomicInteger();
        sync = syncWith(new InMemoryLicensing() {
            @Override
            public Optional<LicenseState> findLicense(final Account account, final String number) {
                lookups.incrementAndGet();
                return GRANT.equals(number) ? Optional.empty()
                        : Optional.of(new LicenseState(false, "r0", "c1", "E0"));
            }
        });

        refund("r1", null);
        assertThat(sync.adoptNext(NOW)).isTrue();

        assertThat(lookups).as("and the number itself").hasValue(1001);
        assertThat(units()).hasSize(1000);
    }

    // nothing found

    @Test
    void nothingFoundWaitsAndIsLookedUpOnce() {
        nlic.licensees.put("c1", new HashMap<>());
        refund("r1", 1);
        refund("r2", 1);
        ledger.reportWaiting();
        assertThat(problems()).as("may still be found").isEmpty();

        syncAll(NOW);
        assertThat(nlic.calls).as("number-1 and the number itself, for both refunds").isEqualTo(2);
        ledger.reportWaiting();
        assertThat(problems()).containsExactly("o1-a: purchase not found");
        assertThat(sync.adoptNext(NOW.plusSeconds(86_400))).isFalse();

        buy("c1", 3);
        syncAll(NOW);
        ledger.reportWaiting();
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertThat(problems()).isEmpty();
    }

    @Test
    void aRefundWhoseOrderIsKnownIsNotLookedUp() {
        buy("c1", 1);
        refund("r1", 1);

        assertThat(sync.adoptNext(NOW)).isFalse();
        assertThat(nlic.calls).isZero();
    }

    @Test
    void aGroupIsReportedOnceAllOfItWasLookedUp() {
        ledger.revoke(new RevocationRequest("s", "o1-a", null, "x", null, Report.GROUP, "g", "e1"));
        ledger.revoke(new RevocationRequest("s", "o1-b", null, "x", null, Report.GROUP, "g", "e1"));

        assertThat(sync.adoptNext(NOW)).isTrue();
        ledger.reportWaiting();
        assertThat(problems()).isEmpty();

        assertThat(sync.adoptNext(NOW)).isTrue();
        ledger.reportWaiting();
        assertThat(problems()).containsExactly("e1: purchase not found");
    }

    // licenses of others

    @ParameterizedTest
    @CsvSource({ "o1-a, 1, true", "o1-a, 1, false", "o1-a-1, 1, false" })
    void aLicenseOfAnotherSourceIsNotTaken(final String number, final int bought, final boolean suffixed) {
        sync = syncWith(nlic, SHARED);
        nlic.licensees.put("c1", new HashMap<>());
        ledger.grant(new GrantRequest("t", number, "c1", "a", "E1", Map.of(), bought, suffixed));
        syncAll(NOW);
        assertThat(nlic.activeLicenses()).hasSize(1);
        final int changes = changes().size();

        refund("r1", null);
        syncAll(NOW);
        ledger.reportWaiting();

        assertThat(nlic.activeLicenses()).hasSize(1);
        assertThat(changes()).hasSize(changes);
        assertThat(problems()).containsExactly("o1-a: purchase not found");
        assertThat(jdbc.sql("SELECT source FROM license_grant").query(String.class).list()).containsExactly("t");
    }

    @Test
    void onlyTheNumbersOfTheOtherGrantAreItsOwn() {
        sync = syncWith(nlic, SHARED);
        existing("c1", "o1-a-1", "o1-a-2");
        ledger.grant(new GrantRequest("t", "o1-a-3", "c1", "a", "E1", Map.of(), 1, false));
        // has o1-a-1-1 to o1-a-1-5
        ledger.grant(new GrantRequest("t", "o1-a-1", "c1", "a", "E1", Map.of(), 5, true));

        refund("r1", null);
        syncAll(NOW);

        assertThat(nlic.licenses.get("o1-a-1").active).isFalse();
        assertThat(nlic.licenses.get("o1-a-2").active).isFalse();
        assertThat(nlic.licenses.get("o1-a-3").active).isTrue();
    }

    @Test
    void aSourceWithAnotherServerCanHaveTheSameNumbers() {
        existing("c1", "o1-a-1");
        ledger.grant(new GrantRequest("elsewhere", GRANT, "c1", "a", "E1", Map.of(), 1, true));

        refund("r1", null);
        assertThat(sync.adoptNext(NOW)).isTrue();

        assertThat(units()).containsExactly("1 ACTIVE");
    }

    @Test
    void aSourceThatIsGoneMayHaveHadTheSameAccount() {
        existing("c1", "o1-a-1");
        ledger.grant(new GrantRequest("gone", GRANT, "c1", "a", "E1", Map.of(), 1, true));

        refund("r1", null);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
    }

    // licenses that may be of another source, which the ledger does not know either

    @Test
    void withTwoSourcesTheTemplateShowsWhoseLicensesTheyAre() {
        sync = syncWith(nlic, SHARED);
        existing("c1", "o1-a-1", "o1-a-2");

        refund("r1", 1);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertThat(problems()).isEmpty();
    }

    @Test
    void withTwoSourcesOneLicenseOfAnotherTemplateIsEnoughToLeaveAll() {
        sync = syncWith(nlic, SHARED);
        existing("c1", "o1-a-1");
        nlic.createLicense(null, "c1", "E9", "o1-a-2", Map.of());

        refund("r1", null);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
        assertNotAdopted();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "unmapped")
    void withTwoSourcesTheProductMustBeKnown(final String product) {
        sync = syncWith(nlic, SHARED);
        existing("c1", "o1-a-1");

        ledger.revoke(new RevocationRequest("s", GRANT, product, "r1", null, Report.ALWAYS, null, null));
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertNotAdopted();
    }

    @Test
    void withTwoSourcesRevocationsMustNotNameDifferentProducts() {
        sync = syncWith(nlic, SHARED);
        existing("c1", "o1-a-1");

        refund("r1", null);
        ledger.revoke(new RevocationRequest("s", GRANT, "b", "r2", null, Report.ALWAYS, null, null));
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertNotAdopted();
    }

    /** As for a source written in Java. */
    @Test
    void withTwoSourcesOneWithoutAProductMapTakesNothing() {
        sync = syncWith(nlic, Map.of("s", source("secret", "", null, null), "t", OTHER));
        existing("c1", "o1-a-1");

        refund("r1", null);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertNotAdopted();
    }

    @Test
    void aSourceThatIsNotConfiguredDoesNotCount() {
        // the entry of a shipped source that is not used: every value is blank
        final GatewayProperties.Source unused =
                new GatewayProperties.Source("", "", "", List.of(), false, null, null);
        sync = syncWith(nlic, Map.of("s", source("secret", "", null, null), "t", unused));
        existing("c1", "o1-a-1");

        refund("r1", null);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(problems()).isEmpty();
    }

    @Test
    void aDismissedDoubtIsReportedAnewWithTheNextRefundButNotWithTheSame() {
        existing("c1", "o1-a-1");
        existing("c2", "o1-a-2");
        refund("r1", 1);
        syncAll(NOW);
        ledger.dismiss(ledger.problems().getFirst());

        refund("r1", 1);
        syncAll(NOW);
        assertThat(problems()).isEmpty();

        refund("r2", 1);
        syncAll(NOW);
        assertThat(problems()).containsExactly("o1-a: licenses belong to different licensees");
        assertThat(changes()).hasSize(2);
    }

    @Test
    void aDismissedPurchaseOfAnotherCustomerIsReportedAnewWithTheNext() {
        threeOfWhichOneIsRefunded();
        refund("r1", 1);
        syncAll(NOW);
        buy("c2", 3);
        assertThat(problems()).containsExactly("o1-a: " + ANOTHER_LICENSEE);
        ledger.dismiss(ledger.problems().getFirst());

        buy("c3", 3);

        assertThat(problems()).containsExactly("o1-a: " + ANOTHER_LICENSEE);
    }

    private void assertNotAdopted() {
        assertThat(count("license_grant")).isZero();
        assertThat(changes()).extracting(change -> change.get("type")).containsExactly("attention.needed");
        assertThat(problems()).containsExactly("o1-a: owner of the license is not certain");
        assertThat(sync.adoptNext(NOW.plusSeconds(86_400))).as("looked up once").isFalse();
    }

    @Test
    void licensesOfDifferentLicenseesAreLeftAlone() {
        existing("c1", "o1-a-1");
        existing("c2", "o1-a-2");

        refund("r1", null);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
        assertThat(count("license_grant")).isZero();
        assertThat(problems()).containsExactly("o1-a: licenses belong to different licensees");
        assertThat(sync.adoptNext(NOW.plusSeconds(86_400))).as("looked up once").isFalse();
    }

    // the order arrives after all

    @Test
    void theOrderArrivingAfterAdoptionFillsInTheRest() {
        threeOfWhichOneIsRefunded();
        refund("r2", 1);
        syncAll(NOW);

        ledger.grant(new GrantRequest("s", GRANT, "c1", "a2", "E1", Map.of("p", "v"), 3, true));
        syncAll(NOW);

        assertThat(jdbc.sql("SELECT customer_number, product, template, properties, bought FROM license_grant")
                .query().singleRow()).containsEntry("customer_number", "c1").containsEntry("product", "a2")
                .containsEntry("template", "E1").containsEntry("properties", "{\"p\":\"v\"}")
                .containsEntry("bought", 3);
        assertThat(nlic.licenses).hasSize(3);
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertThat(changes()).hasSize(1);
        assertThat(problems()).isEmpty();
    }

    @Test
    void unitsBeyondThoseFoundAreCreatedWithTheOrder() {
        existing("c1", "o1-a-1", "o1-a-2");
        refund("r1", 1);
        syncAll(NOW);

        buy("c1", 4);
        syncAll(NOW);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-3", "o1-a-4");
        assertThat(nlic.licenses.get("o1-a-4").template).isEqualTo("E1");
        assertThat(changes()).extracting(change -> change.get("type")).containsExactly("license.deactivated",
                "license.created", "license.created");
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 3 })
    void anOrderOfAnotherCustomerDoesNotGetTheLicenses(final int bought) {
        existing("c1", "o1-a-1", "o1-a-2");
        nlic.licensees.put("c2", new HashMap<>());
        refund("r1", 1);
        syncAll(NOW);

        buy("c2", bought);
        syncAll(NOW);

        assertThat(jdbc.sql("SELECT customer_number FROM license_grant").query(String.class).single())
                .isEqualTo("c1");
        assertThat(nlic.licenses).containsOnlyKeys("o1-a-1", "o1-a-2");
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
        assertThat(problems()).containsExactly("o1-a: " + ANOTHER_LICENSEE);

        buy("c1", 2);
        assertThat(problems()).as("the right order").isEmpty();
    }

    @Test
    void anOrderArrivingDuringTheLookupWins() {
        final InMemoryLicensing busy = new InMemoryLicensing() {
            @Override
            public Optional<LicenseState> findLicense(final Account account, final String number) {
                if ("o1-a-2".equals(number) && count("license_grant") == 0) {
                    buy("c1", 2);
                }
                return super.findLicense(account, number);
            }
        };
        busy.licensees.put("c1", new HashMap<>());
        busy.createLicense(null, "c1", "E1", "o1-a-1", Map.of());
        sync = syncWith(busy);
        refund("r1", 1);

        assertThat(sync.adoptNext(NOW)).isTrue();
        assertThat(units()).as("left to the sync of the order").isEmpty();
        assertThat(jdbc.sql("SELECT looked_up FROM revocation").query(Boolean.class).single()).isTrue();

        syncAll(NOW);
        assertThat(busy.activeLicenses()).containsExactly("o1-a-1");
        assertThat(problems()).isEmpty();
    }

    // failures

    @Test
    void anOutageDuringTheLookupIsRetried() {
        existing("c1", "o1-a-1", "o1-a-2");
        refund("r1", 1);
        nlic.failAfter = nlic.calls + 1;

        syncAll(NOW);
        ledger.reportWaiting();
        assertThat(count("license_grant")).as("half of a lookup is none").isZero();
        assertThat(problems()).isEmpty();
        assertThat(nextLookup()).isEqualTo(NOW.plusSeconds(60));
        assertThat(sync.adoptNext(NOW.plusSeconds(59))).isFalse();

        nlic.failAfter = Integer.MAX_VALUE;
        syncAll(NOW.plusSeconds(60));
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
    }

    @Test
    void fiveFailedLookupsNeedAttentionAndSuccessResolves() {
        existing("c1", "o1-a-1");
        refund("r1", 1);
        nlic.offline = true;
        syncAll(NOW);
        // another refund is tried at once, and does not start the count again
        refund("r2", 1);
        syncAll(NOW);
        assertThat(jdbc.sql("SELECT attempts FROM revocation").query(Integer.class).list()).containsExactly(2, 2);
        assertThat(nextLookup()).isEqualTo(NOW.plusSeconds(120));

        syncAll(nextLookup());
        syncAll(nextLookup());
        assertThat(problems()).isEmpty();
        syncAll(nextLookup());
        assertThat(problems()).containsExactly("o1-a: Timeout");
        assertThat(changes()).extracting(change -> change.get("type")).containsExactly("attention.needed");

        nlic.offline = false;
        syncAll(nextLookup());
        assertThat(problems()).containsExactly("o1-a: refund exceeds purchase");
        assertThat(nlic.activeLicenses()).isEmpty();
    }

    @Test
    void aSourceThatIsGoneIsReportedAndOthersCarryOn() {
        existing("c1", "o1-a-1");
        ledger.revoke(new RevocationRequest("gone", "o9-a", "a", "r1", 1, Report.ALWAYS, null, null));
        refund("r1", 1);
        syncAll(NOW);
        assertThat(nlic.activeLicenses()).isEmpty();

        for (int attempt = 2; attempt <= 5; attempt++) {
            syncAll(nextLookup());
        }
        assertThat(problems()).containsExactly("o9-a: source not configured");
    }

    @Test
    void theHookRunsBeforeEachCallAndCanEndTheLookup() {
        existing("c1", "o1-a-1", "o1-a-2");
        refund("r1", 1);
        final int before = nlic.calls;
        final int[] allowed = { 1 };
        sync.beforeEachCall(() -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (allowed[0]-- == 0) {
                throw new CancellationException();
            }
        });

        assertThatThrownBy(() -> sync.adoptNext(NOW)).isInstanceOf(CancellationException.class);

        assertThat(nlic.calls).isEqualTo(before + 1);
        assertThat(jdbc.sql("SELECT looked_up, attempts, next_attempt_at FROM revocation").query().singleRow())
                .containsEntry("looked_up", false).containsEntry("attempts", 0)
                .containsEntry("next_attempt_at", null);
    }

    @Test
    void logsNoAddress(final CapturedOutput output) {
        final String address = "jane@x.test";
        existing(address, address + "-1");
        ledger.revoke(new RevocationRequest("s", address, address, address, 1, Report.ALWAYS, null, null));
        nlic.offline = true;
        syncAll(NOW);
        nlic.offline = false;
        syncAll(nextLookup());

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(output.getAll()).contains("licenses taken over: 1").doesNotContain("jane");
    }

    private void threeOfWhichOneIsRefunded() {
        existing("c1", "o1-a-1", "o1-a-2", "o1-a-3");
        nlic.deactivateLicense(null, "o1-a-3", "r1");
    }

    private void existing(final String licensee, final String... licenses) {
        nlic.licensees.put(licensee, new HashMap<>());
        for (final String license : licenses) {
            nlic.createLicense(null, licensee, "E0", license, Map.of());
        }
    }

    private void refund(final String reason, final Integer units) {
        ledger.revoke(new RevocationRequest("s", GRANT, "a", reason, units, Report.ALWAYS, null, null));
    }

    private void buy(final String customer, final int bought) {
        ledger.grant(new GrantRequest("s", GRANT, customer, "a", "E1", Map.of(), bought, true));
    }

    private static GatewayProperties.Source source(final String secret, final String products, final String apiKey,
            final String baseUrl) {
        return new GatewayProperties.Source(secret, "P1", products, List.of(), false, apiKey, baseUrl);
    }

    private GrantSync syncWith(final InMemoryLicensing licensing) {
        return syncWith(licensing, Map.of("s", source("secret", "", null, null),
                "elsewhere", source("secret", "", null, "http://elsewhere")));
    }

    private GrantSync syncWith(final InMemoryLicensing licensing,
            final Map<String, GatewayProperties.Source> sources) {
        return new GrantSync(ledger, licensing, new Accounts(new GatewayProperties(
                new GatewayProperties.Netlicensing("http://nlic", "key"), null, sources, null)));
    }

    /** As the worker does. */
    private void syncAll(final Instant now) {
        int rounds = 0;
        while (sync.syncNext(now) || sync.adoptNext(now)) {
            assertThat(++rounds).as("rounds").isLessThan(10);
        }
    }

    private Instant nextLookup() {
        return jdbc.sql("SELECT MAX(next_attempt_at) FROM revocation WHERE NOT looked_up")
                .query(OffsetDateTime.class).single().toInstant();
    }

    private List<String> problems() {
        return ledger.problems().stream().map(problem -> problem.reference() + ": " + problem.reason()).toList();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> changes() {
        final JsonMapper json = JsonMapper.builder().build();
        return jdbc.sql("SELECT fields FROM change_log ORDER BY seq").query(String.class).list().stream()
                .map(fields -> (Map<String, Object>) json.readValue(fields, Map.class)).toList();
    }

    private List<String> units() {
        return jdbc.sql("""
                SELECT u.n || ' ' || u.state FROM license_unit u JOIN license_grant g ON g.id = u.grant_id
                WHERE g.source = 's' ORDER BY u.n
                """).query(String.class).list();
    }

    private int count(final String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }
}
