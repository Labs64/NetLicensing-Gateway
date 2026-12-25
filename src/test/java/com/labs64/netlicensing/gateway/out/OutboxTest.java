package com.labs64.netlicensing.gateway.out;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.labs64.netlicensing.gateway.inbox.ExampleInbox;
import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.ledger.Grant;
import com.labs64.netlicensing.gateway.ledger.GrantRequest;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;
import com.labs64.netlicensing.gateway.sync.GrantSync;

import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
abstract class OutboxTest {

    /** Later than the changes, which get the real time. */
    private static final Instant NOW = Instant.now().plusSeconds(60);
    private static final Duration WEEK = Duration.ofDays(7);

    private final FakeTarget crm = new FakeTarget("crm");
    private final FakeTarget chat = new FakeTarget("chat");
    private DataSource database;
    private JdbcClient jdbc;
    private Ledger ledger;

    abstract DataSource database();

    @BeforeEach
    void open() {
        database = database();
        jdbc = JdbcClient.create(database);
        ledger = new Ledger(database);
    }

    private Outbox outbox(final ChangeTarget... targets) {
        return FakeTarget.outbox(database, targets);
    }

    private Grant buy(final String number) {
        ledger.customer("s", "P1", "c1", null, Map.of());
        ledger.grant(new GrantRequest("s", number, "c1", "a", "E1", Map.of(), 1, true));
        return ledger.dueGrants(Instant.now(), 100).stream().filter(grant -> grant.number().equals(number)).findFirst()
                .orElseThrow();
    }

    private Grant create(final String number) {
        final Grant grant = buy(number);
        ledger.unitCreated(grant, 1);
        return grant;
    }

    private void deliverAll(final Outbox outbox, final String target, final Instant now) {
        while (outbox.deliverNext(target, now)) {
            // goes on with the next one
        }
    }

    private Map<String, Object> delivery(final String target) {
        return jdbc.sql("SELECT state, attempts, last_error FROM delivery WHERE target = ?").param(target).query()
                .singleRow();
    }

    private List<String> states(final String target) {
        return jdbc.sql("SELECT state FROM delivery WHERE target = ? ORDER BY change_seq").param(target)
                .query(String.class).list();
    }

    private int count(final String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }

    @Test
    void everyTargetHearsWhatTheLedgerRecorded() {
        ledger.link("s", "c1", "mycrm", "crm-77");
        ledger.unitDeactivated(create("o1"), 1, "r-1");
        ledger.report(new Problem("k", "event", "s", "evt-1", "unmapped product"), true);
        final Outbox outbox = outbox(crm, chat);

        outbox.dispatch();
        deliverAll(outbox, "crm", NOW);
        deliverAll(outbox, "chat", NOW);

        final JsonMapper json = JsonMapper.builder().build();
        final List<String> recorded = jdbc.sql("SELECT fields FROM change_log ORDER BY seq").query(String.class)
                .list();
        assertThat(crm.changes).extracting(change -> json.writeValueAsString(change.toMap()))
                .containsExactlyElementsOf(recorded).hasSize(3);
        assertThat(crm.changes.getFirst().customerIds()).containsExactly(Map.entry("mycrm", "crm-77"));
        assertThat(chat.changes).isEqualTo(crm.changes);
        assertThat(states("crm")).containsOnly("DONE");
    }

    @Test
    void aLicenseNumberThatMayBeAnAddressIsNeitherSentNorLogged(final CapturedOutput output) {
        create("jane@x.test");
        crm.failure = "HTTP 500";
        final Outbox outbox = outbox(crm);
        outbox.dispatch();
        deliverAll(outbox, "crm", NOW);
        crm.failure = null;
        deliverAll(outbox, "crm", NOW.plusSeconds(60));

        assertThat(crm.heard()).containsExactly("license.created ***");
        assertThat(output.getAll()).contains("HTTP 500").doesNotContain("jane");
    }

    @Test
    void aStopAtAnyPointLosesNothing() {
        final Grant grant = create("o1");
        // between the change and its deliveries
        outbox(crm).dispatch();
        ledger.unitDeactivated(grant, 1, null);
        // between two deliveries
        final Outbox second = outbox(crm);
        second.dispatch();
        assertThat(second.deliverNext("crm", NOW)).isTrue();

        final Outbox third = outbox(crm);
        third.dispatch();
        deliverAll(third, "crm", NOW);

        assertThat(crm.heard()).containsExactly("license.created o1-1", "license.deactivated o1-1");
        assertThat(third.deliverNext("crm", NOW.plus(WEEK))).isFalse();
    }

    @Test
    void aTargetThatIsDownLeavesTheOthersUnaffected() {
        create("o1");
        create("o2");
        crm.failure = "HTTP 503";
        final Outbox outbox = outbox(crm, chat);
        outbox.dispatch();

        deliverAll(outbox, "crm", NOW);
        deliverAll(outbox, "chat", NOW);

        assertThat(chat.heard()).containsExactly("license.created o1-1", "license.created o2-1");
        assertThat(states("crm")).containsExactly("WAITING", "WAITING");
    }

    @Test
    void theChangesOfOneLicenseWaitForEachOtherAndOthersGoOn() {
        ledger.unitDeactivated(create("o1"), 1, null);
        create("o2");
        crm.failure = "Timeout";
        final Outbox outbox = outbox(crm);
        outbox.dispatch();
        assertThat(outbox.deliverNext("crm", NOW)).isTrue();
        crm.failure = null;

        deliverAll(outbox, "crm", NOW);
        assertThat(crm.heard()).containsExactly("license.created o2-1");

        deliverAll(outbox, "crm", NOW.plusSeconds(60));
        assertThat(crm.heard()).containsExactly("license.created o2-1", "license.created o1-1",
                "license.deactivated o1-1");
    }

    @Test
    void changesWithoutALicenseHoldNothingBack() {
        crm.failure = "Timeout";
        ledger.report(new Problem("k1", "event", "s", "evt-1", "r"), true);
        final Outbox outbox = outbox(crm);
        outbox.dispatch();
        assertThat(outbox.deliverNext("crm", NOW)).isTrue();
        crm.failure = null;
        ledger.report(new Problem("k2", "event", "s", "evt-2", "r"), true);
        create("o1");
        outbox.dispatch();

        deliverAll(outbox, "crm", NOW);

        assertThat(crm.changes).extracting(Change::type).containsExactly("attention.needed", "license.created");
        assertThat(crm.changes.getFirst().reference()).isEqualTo("evt-2");
    }

    @Test
    void newDeliveriesComeBeforeRepeatedOnes() {
        crm.failure = "Timeout";
        create("o1");
        final Outbox outbox = outbox(crm);
        outbox.dispatch();
        outbox.deliverNext("crm", NOW);
        create("o2");
        outbox.dispatch();
        crm.failure = null;

        outbox.deliverNext("crm", NOW.plusSeconds(3600));

        assertThat(crm.heard()).containsExactly("license.created o2-1");
    }

    @Test
    void theDelayDoublesUpToAnHour() {
        create("o1");
        crm.failure = "HTTP 400";
        final Outbox outbox = outbox(crm);
        outbox.dispatch();
        Instant now = NOW;
        for (final int minutes : List.of(1, 2, 4, 8, 16, 32, 60, 60)) {
            assertThat(outbox.deliverNext("crm", now)).isTrue();
            assertThat(outbox.deliverNext("crm", now.plus(Duration.ofMinutes(minutes)).minusMillis(1))).isFalse();
            now = now.plus(Duration.ofMinutes(minutes));
        }

        assertThat(delivery("crm")).containsEntry("state", "WAITING").containsEntry("attempts", 8)
                .containsEntry("last_error", "HTTP 400");
        crm.failure = null;
        assertThat(outbox.deliverNext("crm", now)).isTrue();
        assertThat(delivery("crm")).containsEntry("state", "DONE").containsEntry("last_error", null);
    }

    @Test
    void after7DaysADeliveryFailsAndHoldsNothingBack(final CapturedOutput output) {
        final Grant grant = create("o1");
        crm.failure = "HTTP 410";
        final Outbox outbox = outbox(crm);
        outbox.dispatch();
        // the time since the change does not count
        final Instant first = NOW.plus(WEEK);
        outbox.deliverNext("crm", first);
        ledger.unitDeactivated(grant, 1, null);
        outbox.dispatch();
        final int changes = count("change_log");

        outbox.deliverNext("crm", first.plus(WEEK).minusSeconds(1));
        assertThat(states("crm")).containsExactly("WAITING", "WAITING");
        assertThat(output.getAll()).doesNotContain("ERROR");

        final Instant last = first.plus(WEEK).plusSeconds(3600);
        outbox.deliverNext("crm", last);
        assertThat(states("crm")).containsExactly("FAILED", "WAITING");
        final String id = jdbc.sql("SELECT id FROM change_log ORDER BY seq LIMIT 1").query(String.class).single();
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.kind()).isEqualTo("delivery");
            assertThat(problem.source()).isEqualTo("s");
            assertThat(problem.reference()).isEqualTo(id + "/crm");
            assertThat(problem.reason()).isEqualTo("HTTP 410");
        });
        assertThat(output.getAll().lines().filter(line -> line.contains("ERROR"))).singleElement().asString()
                .contains(id + "/crm");
        assertThat(count("change_log")).as("nobody is told").isEqualTo(changes);

        crm.failure = null;
        deliverAll(outbox, "crm", last);
        assertThat(crm.heard()).containsExactly("license.deactivated o1-1");
    }

    @Test
    void aTargetEnabledLaterHearsNothingOld() {
        create("o1");
        outbox().dispatch();
        create("o2");
        outbox(crm).dispatch();
        create("o3");
        final Outbox outbox = outbox(crm, chat);
        outbox.dispatch();

        deliverAll(outbox, "chat", NOW);
        deliverAll(outbox, "crm", NOW);

        assertThat(chat.heard()).containsExactly("license.created o3-1");
        assertThat(crm.heard()).containsExactly("license.created o2-1", "license.created o3-1");
    }

    @Test
    void aChangeThatNobodyWantsIsDoneWith() {
        create("o1");
        final Outbox outbox = outbox(new FakeTarget("crm") {
            @Override
            public boolean wants(final Change change) {
                return false;
            }
        });
        final List<String> woken = new ArrayList<>();
        outbox.onDispatched(() -> woken.add("woken"));

        outbox.dispatch();

        assertThat(count("delivery")).isZero();
        assertThat(woken).isEmpty();
        assertThat(jdbc.sql("SELECT dispatched FROM change_log").query(Boolean.class).single()).isTrue();
    }

    @Test
    void anyNumberOfChangesIsDispatchedOnce() {
        for (int n = 1; n <= 250; n++) {
            jdbc.sql("INSERT INTO change_log (id, type, fields, created_at) VALUES (?, 't', ?, ?)")
                    .params("c" + n, "{\"id\":\"c" + n + "\",\"type\":\"t\",\"version\":1,\"at\":\"" + NOW + "\"}",
                            NOW.atOffset(ZoneOffset.UTC)).update();
        }
        final Outbox outbox = outbox(crm);
        final List<Integer> woken = new ArrayList<>();
        outbox.onDispatched(() -> woken.add(count("delivery")));

        outbox.dispatch();
        outbox.dispatch();

        assertThat(count("delivery")).isEqualTo(250);
        assertThat(woken).containsExactly(250);
    }

    @Test
    void aRepeatedEventIsDeliveredOnce() {
        final ExampleInbox shop = new ExampleInbox(database, "a=E1");
        final GrantSync sync = new GrantSync(ledger, new InMemoryLicensing(), ExampleInbox.accounts());
        final Outbox outbox = outbox(crm);
        for (int time = 1; time <= 2; time++) {
            shop.buy("o1", "a", 2);
            shop.applyAll();
            while (sync.syncNext(NOW)) {
                // goes on with the next one
            }
            outbox.dispatch();
            deliverAll(outbox, "crm", NOW);
        }

        assertThat(crm.heard()).containsExactly("license.created o1-a-1", "license.created o1-a-2");
        assertThat(count("delivery")).isEqualTo(2);
    }

    /** Such as a condition on a field that the change does not have. */
    @Test
    void ifItIsNotCertainWhetherAChangeIsWantedItsDeliverySaysWhy(final CapturedOutput output) {
        create("o1");
        final FakeTarget odd = new FakeTarget("odd") {
            @Override
            public boolean wants(final Change change) {
                throw new IllegalStateException("private");
            }
        };
        odd.failure = "odd.yaml:4";
        final Outbox outbox = outbox(odd, crm);

        outbox.dispatch();
        deliverAll(outbox, "odd", NOW);
        deliverAll(outbox, "crm", NOW);

        assertThat(delivery("odd")).containsEntry("state", "WAITING").containsEntry("last_error", "odd.yaml:4");
        assertThat(crm.changes).hasSize(1);
        assertThat(output.getAll()).contains("odd.yaml:4").doesNotContain("private");
    }

    /** Its file may have changed since. */
    @Test
    void aChangeThatIsNoLongerWantedIsNotSent() {
        create("o1");
        outbox(crm).dispatch();
        final FakeTarget changed = new FakeTarget("crm") {
            @Override
            public boolean wants(final Change change) {
                return false;
            }
        };

        deliverAll(outbox(changed), "crm", NOW);

        assertThat(changed.changes).isEmpty();
        assertThat(states("crm")).containsExactly("DISMISSED");
    }

    @Test
    void anyErrorOfATargetIsAFailureWithoutItsMessage(final CapturedOutput output) {
        create("o1");
        create("o2");
        final List<Throwable> errors = new ArrayList<>(List.of(new IllegalStateException("private"),
                new StackOverflowError("private")));
        final Outbox outbox = outbox(new FakeTarget("crm") {
            @Override
            public void deliver(final Change change) {
                final Throwable error = errors.removeFirst();
                if (error instanceof Error serious) {
                    throw serious;
                }
                throw (RuntimeException) error;
            }
        });
        outbox.dispatch();

        deliverAll(outbox, "crm", NOW);

        assertThat(jdbc.sql("SELECT last_error FROM delivery ORDER BY change_seq").query(String.class).list())
                .containsExactly("IllegalStateException", "StackOverflowError");
        assertThat(output.getAll()).doesNotContain("private");
    }

    @Test
    void theSameDeliveryDoesNotRunTwiceAtOnceAndNoTransactionIsOpen() throws Exception {
        create("o1");
        create("o2");
        final CountDownLatch called = new CountDownLatch(1);
        final CountDownLatch answered = new CountDownLatch(1);
        final List<Boolean> open = new ArrayList<>();
        final FakeTarget slow = new FakeTarget("crm") {
            @Override
            public void deliver(final Change change) throws DeliveryException {
                open.add(TransactionSynchronizationManager.isActualTransactionActive());
                called.countDown();
                try {
                    answered.await(30, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                super.deliver(change);
            }
        };
        final Outbox outbox = outbox(slow, chat);
        outbox.dispatch();
        final CompletableFuture<Boolean> first = CompletableFuture.supplyAsync(() -> outbox.deliverNext("crm", NOW));
        assertThat(called.await(30, TimeUnit.SECONDS)).isTrue();

        assertThat(outbox.deliverNext("crm", NOW)).isFalse();
        assertThat(outbox.deliverNext("chat", NOW)).as("another target").isTrue();
        answered.countDown();
        assertThat(first.get(30, TimeUnit.SECONDS)).isTrue();

        deliverAll(outbox, "crm", NOW);
        assertThat(slow.heard()).containsExactly("license.created o1-1", "license.created o2-1");
        assertThat(open).containsExactly(false, false);
    }

    @Test
    void aTargetThatIsNotConfiguredKeepsItsDeliveriesFor7Days(final CapturedOutput output) {
        create("o1");
        create("o2");
        outbox(crm, chat).dispatch();
        at("o1-1", NOW);
        at("o2-1", NOW.plusSeconds(3600));
        final Outbox without = outbox(chat);

        assertThat(without.deliverNext("crm", NOW)).isFalse();
        without.giveUpAbandoned(NOW.plus(WEEK).minusSeconds(1));
        assertThat(states("crm")).containsExactly("WAITING", "WAITING");

        without.giveUpAbandoned(NOW.plus(WEEK));
        assertThat(states("crm")).containsExactly("FAILED", "WAITING");
        assertThat(states("chat")).as("still configured").containsExactly("WAITING", "WAITING");
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.reference()).endsWith("/crm");
            assertThat(problem.reason()).isEqualTo("target not configured");
        });
        assertThat(output.getAll().lines().filter(line -> line.contains("ERROR"))).hasSize(1);

        deliverAll(outbox(crm), "crm", NOW.plus(WEEK));
        assertThat(crm.heard()).as("the target is back").containsExactly("license.created o2-1");
    }

    /** The target answers right after the deliveries of all finished changes were deleted. */
    @Test
    void aDeliveryThatEndsDuringTheCleanupKeepsItsChange() {
        create("o1");
        create("o2");
        final Outbox outbox = outbox(crm, chat);
        outbox.dispatch();
        deliverAll(outbox, "chat", NOW);
        outbox.deliverNext("crm", NOW);
        final Outbox cleanup = FakeTarget.outbox(beforeStatement("DELETE FROM change_log",
                () -> outbox.deliverNext("crm", NOW)), crm, chat);

        cleanup.deleteDelivered(NOW.plus(WEEK));

        assertThat(states("crm")).containsExactly("DONE");
        assertThat(jdbc.sql("SELECT license FROM change_log").query(String.class).list()).containsExactly("o2-1");

        outbox.deleteDelivered(NOW.plus(WEEK));
        assertThat(count("delivery")).isZero();
        assertThat(count("change_log")).isZero();
    }

    /** The same database, but something else happens right before a statement. */
    private DataSource beforeStatement(final String start, final Runnable other) {
        return new DelegatingDataSource(database) {
            @Override
            public Connection getConnection() throws SQLException {
                final Connection connection = super.getConnection();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                            if ("prepareStatement".equals(method.getName()) && args[0].toString().startsWith(start)) {
                                CompletableFuture.runAsync(other).get(30, TimeUnit.SECONDS);
                            }
                            return method.invoke(connection, args);
                        });
            }
        };
    }

    private void at(final String license, final Instant time) {
        final OffsetDateTime created = time.atOffset(ZoneOffset.UTC);
        jdbc.sql("UPDATE change_log SET created_at = ? WHERE license = ?").params(created, license).update();
    }
}
