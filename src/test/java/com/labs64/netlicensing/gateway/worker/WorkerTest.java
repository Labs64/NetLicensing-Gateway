package com.labs64.netlicensing.gateway.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import com.labs64.netlicensing.gateway.inbox.ExampleInbox;
import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.CreateResult;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;
import com.labs64.netlicensing.gateway.licensing.LicensingException;
import com.labs64.netlicensing.gateway.out.ChangeTarget;
import com.labs64.netlicensing.gateway.out.DeliveryException;
import com.labs64.netlicensing.gateway.out.FakeTarget;
import com.labs64.netlicensing.gateway.out.Outbox;
import com.labs64.netlicensing.gateway.sync.GrantSync;

@ExtendWith(OutputCaptureExtension.class)
abstract class WorkerTest {

    private static final Duration LONG = Duration.ofSeconds(40);
    private static final Duration CALL = Duration.ofSeconds(30);
    /** How long a stop waits for a running delivery. */
    private static final Duration DELIVERY = Duration.ofSeconds(1);

    /** One container: receives events and works on them if it holds the lease. */
    private final class Container {

        final ExampleInbox shop;
        final Worker worker;

        Container(final DataSource storage, final String owner, final Lease lease, final InMemoryLicensing licensing,
                final ChangeTarget... targets) {
            shop = new ExampleInbox(storage, "a=E1");
            final Ledger ledger = new Ledger(storage);
            final Outbox outbox = FakeTarget.outbox(storage, targets);
            worker = new Worker(owner, shop.inbox, new GrantSync(ledger, licensing, ExampleInbox.accounts()), ledger,
                    outbox, lease, new Housekeeping(shop.inbox, ledger, outbox, 30), DELIVERY);
            containers.add(this);
        }

        Container(final String owner, final InMemoryLicensing licensing, final ChangeTarget... targets) {
            this(database, owner, new Lease(database, CALL), licensing, targets);
        }

        Container started() {
            worker.start();
            return this;
        }
    }

    private final List<Container> containers = new ArrayList<>();
    private final InMemoryLicensing nlic = new InMemoryLicensing();
    private DataSource database;
    private JdbcClient jdbc;

    abstract DataSource database();

    @BeforeEach
    void open() {
        database = database();
        jdbc = JdbcClient.create(database);
    }

    @AfterEach
    void stop() {
        containers.forEach(container -> container.worker.stop());
    }

    @Test
    void twoWorkersHaveTheResultOfOne() {
        haveTheResultOfOne(new Container("a", nlic).started(), new Container("b", nlic).started());
    }

    /** As after a lease that ran out while its owner was still busy. */
    @Test
    void twoWorkersThatBothThinkTheyHoldTheLeaseDoNoHarm() {
        final Lease shared = new Lease(database, CALL) {
            @Override
            public boolean acquire(final String owner, final Instant now) {
                return true;
            }
        };

        haveTheResultOfOne(new Container(database, "a", shared, nlic).started(),
                new Container(database, "b", shared, nlic).started());
    }

    private void haveTheResultOfOne(final Container first, final Container second) {
        for (int order = 1; order <= 50; order++) {
            // the source sends every event twice, and any container may get it
            (order % 2 == 0 ? first : second).shop.buy("o" + order, "a", 2);
            (order % 3 == 0 ? first : second).shop.buy("o" + order, "a", 2);
        }

        await().atMost(LONG).until(this::nothingIsLeft);

        assertThat(jdbc.sql("SELECT DISTINCT state FROM event").query(String.class).list())
                .containsExactly("APPLIED");
        assertThat(nlic.licenses).hasSize(100);
        assertThat(nlic.activeLicenses()).hasSize(100);
        assertThat(changes()).hasSize(100).doesNotHaveDuplicates();
        assertThat(new Ledger(database).problems()).isEmpty();
    }

    @Test
    void whatAnotherContainerSavedIsFoundWithin5Seconds() {
        new Container("a", nlic).started().shop.buy("o1", "a", 1);
        await().atMost(LONG).until(this::nothingIsLeft);

        // does no work itself, so nobody wakes the one that does
        new Container("b", nlic).shop.buy("o2", "a", 1);

        await().atMost(Duration.ofSeconds(6)).until(() -> nlic.activeLicenses().contains("o2-a-1"));
    }

    @Test
    void whatWasSavedHereIsDoneAtOnce() {
        final Container container = new Container("a", nlic).started();
        for (int order = 1; order <= 3; order++) {
            final String number = "o" + order;
            container.shop.buy(number, "a", 1);
            // three times less than the pause between two looks
            await().atMost(Duration.ofSeconds(3)).until(() -> nlic.activeLicenses().contains(number + "-a-1"));
            await().atMost(LONG).until(this::nothingIsLeft);
        }
    }

    @Test
    void aStopWaitsForTheRunningCallAndStartsNoOther() throws Exception {
        final CountDownLatch called = new CountDownLatch(1);
        final CountDownLatch answered = new CountDownLatch(1);
        final List<Boolean> interrupted = new ArrayList<>();
        final InMemoryLicensing slow = new InMemoryLicensing() {
            @Override
            public CreateResult createLicense(final Account account, final String licenseeNumber,
                    final String templateNumber, final String number, final Map<String, String> properties) {
                called.countDown();
                try {
                    interrupted.add(!answered.await(30, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    interrupted.add(true);
                }
                return super.createLicense(account, licenseeNumber, templateNumber, number, properties);
            }
        };
        final Container container = new Container("a", slow).started();
        container.shop.buy("o1", "a", 3);
        assertThat(called.await(30, TimeUnit.SECONDS)).isTrue();

        final CompletableFuture<Void> stop = CompletableFuture.runAsync(container.worker::stop);
        assertThatThrownBy(() -> stop.get(500, TimeUnit.MILLISECONDS))
                .isInstanceOf(TimeoutException.class);
        assertThat(count("lease")).isEqualTo(1);
        answered.countDown();
        stop.get(30, TimeUnit.SECONDS);

        assertThat(container.worker.isRunning()).isFalse();
        assertThat(interrupted).containsExactly(false);
        assertThat(slow.licenses).containsOnlyKeys("o1-a-1");
        assertThat(jdbc.sql("SELECT n || ' ' || state FROM license_unit").query(String.class).list())
                .containsExactly("1 ACTIVE");
        assertThat(jdbc.sql("SELECT dirty, attempts FROM license_grant").query().singleRow())
                .containsEntry("dirty", true).containsEntry("attempts", 0);
        assertThat(count("lease")).as("free for another container").isZero();
    }

    @Test
    void aStoppedWorkerTakesNoNewWork() {
        final Container container = new Container("a", nlic).started();
        container.shop.buy("o1", "a", 1);
        await().atMost(LONG).until(this::nothingIsLeft);
        container.worker.stop();

        container.shop.buy("o2", "a", 1);
        assertThat(nothingIsLeft()).isFalse();

        container.worker.start();
        await().atMost(LONG).until(this::nothingIsLeft);
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o2-a-1");
    }

    @Test
    void aWorkerThatLostTheLeaseMakesNoFurtherCall() {
        final InMemoryLicensing overtaken = new InMemoryLicensing() {
            @Override
            public CreateResult createLicense(final Account account, final String licenseeNumber,
                    final String templateNumber, final String number, final Map<String, String> properties) {
                if (number.endsWith("-1")) {
                    jdbc.sql("UPDATE lease SET owner = 'other'").update();
                }
                return super.createLicense(account, licenseeNumber, templateNumber, number, properties);
            }
        };
        new Container("a", overtaken).started().shop.buy("o1", "a", 3);
        await().atMost(LONG).until(() -> count("license_unit") == 1);

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
                .until(() -> overtaken.activeLicenses().equals(Set.of("o1-a-1")));
        assertThat(jdbc.sql("SELECT dirty, attempts, last_error FROM license_grant").query().singleRow())
                .containsEntry("dirty", true).containsEntry("attempts", 0).containsEntry("last_error", null);

        jdbc.sql("DELETE FROM lease").update();
        await().atMost(LONG).until(this::nothingIsLeft);
        assertThat(overtaken.activeLicenses()).containsExactly("o1-a-1", "o1-a-2", "o1-a-3");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aLicenseCreatedAfterItsRefundWasSyncedElsewhereIsDeactivated(final boolean answerLost) throws Exception {
        final CountDownLatch called = new CountDownLatch(1);
        final CountDownLatch answered = new CountDownLatch(1);
        final InMemoryLicensing slow = new InMemoryLicensing() {
            @Override
            public CreateResult createLicense(final Account account, final String licenseeNumber,
                    final String templateNumber, final String number, final Map<String, String> properties) {
                called.countDown();
                try {
                    answered.await(60, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                final CreateResult result = super.createLicense(account, licenseeNumber, templateNumber, number,
                        properties);
                if (answerLost) {
                    throw new LicensingException(0, "timeout");
                }
                return result;
            }
        };
        final Container first = new Container("a", slow).started();
        first.shop.buy("o1", "a", 1);
        assertThat(called.await(30, TimeUnit.SECONDS)).isTrue();

        // the lease runs out during the call, and another container finishes the refunded grant
        jdbc.sql("UPDATE lease SET expires_at = CURRENT_TIMESTAMP - INTERVAL '1' SECOND").update();
        final Container second = new Container("b", slow);
        // before it starts, or it would create the license as well
        second.shop.refund("o1", "a");
        second.started();
        // it has found no license, and looks again later as one may still appear
        await().atMost(LONG).until(() -> jdbc.sql("SELECT next_attempt_at IS NOT NULL FROM license_grant")
                .query(Boolean.class).single());
        assertThat(slow.licenses).isEmpty();
        answered.countDown();

        await().atMost(LONG).until(() -> {
            // no need to wait until a failed call is due again
            jdbc.sql("UPDATE license_grant SET next_attempt_at = NULL").update();
            return !slow.licenses.isEmpty() && slow.activeLicenses().isEmpty();
        });
        await().atMost(LONG).until(this::nothingIsLeft);
        assertThat(jdbc.sql("SELECT state FROM license_unit").query(String.class).list()).containsExactly("INACTIVE");
    }

    @Test
    void licensesDoNotWaitForTheLastEvent() {
        final List<Integer> eventsLeft = new CopyOnWriteArrayList<>();
        final InMemoryLicensing watched = new InMemoryLicensing() {
            @Override
            public CreateResult createLicense(final Account account, final String licenseeNumber,
                    final String templateNumber, final String number, final Map<String, String> properties) {
                eventsLeft.add(jdbc.sql("SELECT COUNT(*) FROM event WHERE state = 'NEW'").query(Integer.class)
                        .single());
                return super.createLicense(account, licenseeNumber, templateNumber, number, properties);
            }
        };
        final Container container = new Container("a", watched);
        for (int order = 1; order <= 4; order++) {
            container.shop.buy("o" + order, "a", 1);
        }

        container.started();
        await().atMost(LONG).until(this::nothingIsLeft);

        assertThat(eventsLeft).containsExactly(3, 2, 1, 0);
    }

    @Test
    void failedEventsAreTriedAgainOnceAtTheStart() {
        final ExampleInbox before = new ExampleInbox(database, "");
        before.buy("o1", "a", 1);
        before.buy("o2", "b", 1);
        before.applyAll();
        assertThat(states()).containsExactly("FAILED", "FAILED");
        final ExampleInbox after = new Container("a", nlic).started().shop;

        await().atMost(LONG).until(() -> states().equals(List.of("APPLIED", "FAILED")) && nothingIsLeft());

        // another round
        after.buy("o3", "a", 1);
        await().atMost(LONG).until(() -> nlic.activeLicenses().contains("o3-a-1"));
        assertThat(states()).containsExactly("APPLIED", "FAILED", "APPLIED");
    }

    @Test
    void aRefundIsReportedAsWaitingOnlyIfItsOrderIsNotThere(final CapturedOutput output) {
        final Container container = new Container("a", nlic);
        container.shop.refund("o1", "a");
        container.shop.refund("o2", "a");
        container.shop.buy("o1", "a", 1);
        final Ledger ledger = new Ledger(database);

        container.started();
        await().atMost(LONG).until(() -> !ledger.problems().isEmpty());

        assertThat(ledger.problems()).extracting(Problem::reference).containsExactly("o2-a");
        assertThat(output.getAll()).doesNotContain("reference=o1-a");

        container.shop.buy("o2", "a", 1);
        await().atMost(LONG).until(() -> ledger.problems().isEmpty());
        assertThat(nlic.activeLicenses()).isEmpty();
    }

    @Test
    void aRefundOfALicenseTheLedgerDoesNotKnowIsCarriedOut() {
        nlic.licensees.put("c1", new HashMap<>());
        nlic.createLicense(null, "c1", "E1", "o1-a-1", Map.of());

        new Container("a", nlic).started().shop.refund("o1", "a");

        await().atMost(LONG).until(() -> nlic.activeLicenses().isEmpty());
        await().atMost(LONG).until(this::nothingIsLeft);
        assertThat(jdbc.sql("SELECT type FROM change_log").query(String.class).list())
                .containsExactly("license.deactivated");
    }

    @Test
    void aRefundIsReportedAsWaitingAlsoIfItsLookupHadToBeRepeated() {
        nlic.offline = true;
        final Container container = new Container("a", nlic).started();
        container.shop.refund("o1", "a");
        await().atMost(LONG).until(() -> jdbc.sql("SELECT COUNT(*) FROM revocation WHERE attempts > 0")
                .query(Integer.class).single() == 1);
        final Ledger ledger = new Ledger(database);
        assertThat(ledger.problems()).isEmpty();

        nlic.offline = false;
        // no need to wait until it is due again
        jdbc.sql("UPDATE revocation SET next_attempt_at = NULL").update();
        container.worker.wake();

        await().atMost(LONG).until(() -> !ledger.problems().isEmpty());
        assertThat(ledger.problems()).extracting(Problem::reference).containsExactly("o1-a");
    }

    @Test
    void theWorkerSurvivesAnOutageOfTheDatabase(final CapturedOutput output) {
        final boolean[] down = { false };
        final DataSource storage = new DelegatingDataSource(database) {
            @Override
            public Connection getConnection() throws SQLException {
                if (down[0]) {
                    throw new SQLException("secret");
                }
                return super.getConnection();
            }
        };
        final Container container = new Container(storage, "a", new Lease(storage, CALL), nlic).started();
        container.shop.buy("o1", "a", 1);
        await().atMost(LONG).until(this::nothingIsLeft);

        down[0] = true;
        container.worker.wake();
        await().atMost(LONG).until(() -> output.getAll().contains("CannotGetJdbcConnectionException"));
        down[0] = false;
        container.shop.buy("o2", "a", 1);

        await().atMost(LONG).until(this::nothingIsLeft);
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o2-a-1");
        assertThat(output.getAll()).doesNotContain("secret");
    }

    @Test
    void openProblemsAreSummedUp(final CapturedOutput output) {
        new Container("a", nlic).started().shop.buy("o1", "b", 1);

        // the hourly look may just have been taken, but not before the failed event of this start
        await().atMost(LONG).until(() -> states().equals(List.of("FAILED")));
        containers.getFirst().worker.stop();
        new Container("a", nlic).started();
        await().atMost(LONG).until(() -> output.getAll().contains("need attention"));
    }

    /** Waits in a delivery until it is allowed to end. */
    private static final class SlowTarget extends FakeTarget {

        final CountDownLatch called = new CountDownLatch(1);
        final CountDownLatch answered = new CountDownLatch(1);

        SlowTarget() {
            super("slow");
        }

        @Override
        public void deliver(final Change change) throws DeliveryException {
            called.countDown();
            try {
                answered.await(60, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
            super.deliver(change);
        }
    }

    @Test
    void changesAreDeliveredAtOnceAndASlowTargetDelaysNobody() throws Exception {
        final SlowTarget slow = new SlowTarget();
        final FakeTarget crm = new FakeTarget("crm");
        final Container container = new Container("a", nlic, slow, crm).started();
        container.shop.buy("o1", "a", 1);
        assertThat(slow.called.await(30, TimeUnit.SECONDS)).isTrue();

        for (int order = 2; order <= 4; order++) {
            final String license = "license.created o" + order + "-a-1";
            container.shop.buy("o" + order, "a", 1);
            // less than the pause between two looks
            await().atMost(Duration.ofSeconds(3)).until(() -> crm.heard().contains(license));
        }
        container.shop.refund("o1", "a");
        await().atMost(LONG).until(() -> crm.heard().contains("license.deactivated o1-a-1"));
        assertThat(crm.heard()).hasSize(5);
        assertThat(slow.changes).isEmpty();

        slow.answered.countDown();
        await().atMost(LONG).until(() -> slow.changes.size() == 5);
        assertThat(slow.heard()).containsSubsequence("license.created o1-a-1", "license.deactivated o1-a-1");
    }

    @Test
    void aStopWaitsForTheRunningDeliveryAndStartsNoOther() throws Exception {
        final SlowTarget slow = new SlowTarget();
        final Container container = new Container("a", nlic, slow).started();
        container.shop.buy("o1", "a", 2);
        assertThat(slow.called.await(30, TimeUnit.SECONDS)).isTrue();
        await().atMost(LONG).until(this::nothingIsLeft);

        final CompletableFuture<Void> stop = CompletableFuture.runAsync(container.worker::stop);
        assertThatThrownBy(() -> stop.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        assertThat(count("lease")).as("no other container may deliver now").isEqualTo(1);
        slow.answered.countDown();
        stop.get(30, TimeUnit.SECONDS);

        assertThat(slow.heard()).containsExactly("license.created o1-a-1");
        assertThat(jdbc.sql("SELECT state FROM delivery ORDER BY change_seq").query(String.class).list())
                .containsExactly("DONE", "WAITING");
        assertThat(count("lease")).isZero();
    }

    @Test
    void aStopDoesNotWaitLongerThanADeliveryMayTake() throws Exception {
        final SlowTarget slow = new SlowTarget();
        final Container container = new Container("a", nlic, slow).started();
        container.shop.buy("o1", "a", 1);
        assertThat(slow.called.await(30, TimeUnit.SECONDS)).isTrue();

        CompletableFuture.runAsync(container.worker::stop).get(DELIVERY.toMillis() + 5000, TimeUnit.MILLISECONDS);

        assertThat(container.worker.isRunning()).isFalse();
        assertThat(count("lease")).isZero();
        slow.answered.countDown();
    }

    @Test
    void withoutTheLeaseNothingIsDelivered() {
        final FakeTarget crm = new FakeTarget("crm") {
            @Override
            public void deliver(final Change change) throws DeliveryException {
                super.deliver(change);
                jdbc.sql("UPDATE lease SET owner = 'other'").update();
            }
        };
        // both are there at the first look
        final Ledger ledger = new Ledger(database);
        ledger.report(new Problem("k1", "event", "s", "evt-1", "r"), true);
        ledger.report(new Problem("k2", "event", "s", "evt-2", "r"), true);
        final Container container = new Container("a", nlic, crm).started();
        await().atMost(LONG).until(() -> crm.changes.size() == 1);
        assertThat(count("delivery")).isEqualTo(2);

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).until(() -> crm.changes.size() == 1);

        jdbc.sql("DELETE FROM lease").update();
        container.worker.wake();
        await().atMost(LONG).until(() -> crm.changes.size() == 2);
    }

    /** Creates the first license at once and waits with the second one until it is allowed to go on. */
    private static final class HangingLicensing extends InMemoryLicensing {

        final CountDownLatch called = new CountDownLatch(1);
        final CountDownLatch answered = new CountDownLatch(1);

        @Override
        public CreateResult createLicense(final Account account, final String licenseeNumber,
                final String templateNumber, final String number, final Map<String, String> properties) {
            if (number.endsWith("-2")) {
                called.countDown();
                try {
                    answered.await(60, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            return super.createLicense(account, licenseeNumber, templateNumber, number, properties);
        }
    }

    @Test
    void deliveriesGoOnDuringALongCallButDoNotKeepTheLeaseOfAHungWorker() throws Exception {
        final HangingLicensing hanging = new HangingLicensing();
        final SlowTarget slow = new SlowTarget();
        final Ledger ledger = new Ledger(database);
        ledger.report(new Problem("k1", "event", "s", "evt-1", "r"), true);
        final Container container = new Container("a", hanging, slow).started();
        assertThat(slow.called.await(30, TimeUnit.SECONDS)).isTrue();
        ledger.report(new Problem("k2", "event", "s", "evt-2", "r"), true);
        ledger.report(new Problem("k3", "event", "s", "evt-3", "r"), true);
        container.worker.wake();
        await().atMost(LONG).until(() -> count("delivery") == 3);
        container.shop.buy("o1", "a", 2);
        assertThat(hanging.called.await(30, TimeUnit.SECONDS)).isTrue();
        final Instant expires = expiry();

        slow.answered.countDown();
        await().atMost(LONG).until(() -> slow.changes.size() == 3);
        assertThat(expiry()).as("only the worker renews the lease").isEqualTo(expires);

        // the call has taken so long that a delivery could outlast the lease
        jdbc.sql("UPDATE lease SET expires_at = CURRENT_TIMESTAMP + INTERVAL '9' SECOND").update();
        ledger.report(new Problem("k4", "event", "s", "evt-4", "r"), true);
        FakeTarget.outbox(database, slow).dispatch();
        await().during(Duration.ofSeconds(6)).atMost(Duration.ofSeconds(8)).until(() -> slow.changes.size() == 3);

        hanging.answered.countDown();
        await().atMost(LONG).until(() -> slow.changes.size() == 6);
    }

    private Instant expiry() {
        return jdbc.sql("SELECT expires_at FROM lease").query(OffsetDateTime.class).single().toInstant();
    }

    @Test
    void anIdleWorkerRenewsTheLeaseLongBeforeItsDeliveriesNeedIt() {
        new Container("a", nlic).started();
        await().atMost(LONG).until(() -> count("lease") == 1);
        final Instant first = expiry();

        // one pause between two looks, of 60 seconds that it lasts
        await().atMost(Duration.ofSeconds(7)).until(() -> expiry().isAfter(first));
    }

    @Test
    void eachTargetHasOneThreadAlsoAfterTheLeaseWasLostAndRegained() {
        final Set<Thread> threads = ConcurrentHashMap.newKeySet();
        final Lease watched = new Lease(database, CALL) {
            @Override
            public boolean holds(final String owner, final Instant now, final Duration left) {
                threads.add(Thread.currentThread());
                return super.holds(owner, now, left);
            }
        };
        final FakeTarget crm = new FakeTarget("crm");
        final FakeTarget chat = new FakeTarget("chat");
        final Container container = new Container(database, "a", watched, nlic, crm, chat).started();
        container.shop.buy("o1", "a", 1);
        await().atMost(LONG).until(() -> crm.changes.size() == 1 && chat.changes.size() == 1);

        jdbc.sql("UPDATE lease SET owner = 'other'").update();
        container.shop.buy("o2", "a", 1);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).until(() -> crm.changes.size() == 1);
        jdbc.sql("DELETE FROM lease").update();
        container.worker.wake();
        await().atMost(LONG).until(() -> crm.changes.size() == 2 && chat.changes.size() == 2);

        assertThat(threads).extracting(Thread::getName).containsExactlyInAnyOrder("target crm", "target chat");
    }

    /** What the ledger recorded before a stop is delivered after the next start, without another event. */
    @Test
    void changesOfTheLastRunAreDelivered() {
        new Ledger(database).report(new Problem("k", "event", "s", "evt-1", "r"), true);
        final FakeTarget crm = new FakeTarget("crm");

        new Container("a", nlic, crm).started();

        await().atMost(LONG).until(() -> crm.changes.size() == 1);
    }

    /** The target has the change, but nobody could write that down: so it gets it again. */
    @Test
    void deliveriesSurviveAnOutageOfTheDatabase(final CapturedOutput output) {
        final boolean[] down = { false };
        final FakeTarget crm = new FakeTarget("crm") {
            @Override
            public void deliver(final Change change) throws DeliveryException {
                super.deliver(change);
                down[0] = changes.size() == 1;
            }
        };
        final DataSource storage = new DelegatingDataSource(database) {
            @Override
            public Connection getConnection() throws SQLException {
                if (down[0]) {
                    throw new SQLException("private");
                }
                return super.getConnection();
            }
        };
        final Container container = new Container(storage, "a", new Lease(storage, CALL), nlic, crm).started();
        container.shop.buy("o1", "a", 1);
        await().atMost(LONG).until(() -> output.getAll().contains("Target crm was interrupted"));

        down[0] = false;
        container.shop.buy("o2", "a", 1);

        await().atMost(LONG).until(() -> crm.changes.size() == 3);
        assertThat(crm.heard()).containsExactly("license.created o1-a-1", "license.created o1-a-1",
                "license.created o2-a-1");
        assertThat(crm.changes.get(0)).isEqualTo(crm.changes.get(1));
        assertThat(output.getAll()).doesNotContain("private");
    }

    private boolean nothingIsLeft() {
        return jdbc.sql("""
                SELECT NOT EXISTS (SELECT 1 FROM event WHERE state = 'NEW')
                    AND NOT EXISTS (SELECT 1 FROM license_grant WHERE dirty)
                """).query(Boolean.class).single();
    }

    private List<String> states() {
        return jdbc.sql("SELECT state FROM event ORDER BY id").query(String.class).list();
    }

    private List<String> changes() {
        return jdbc.sql("SELECT license FROM change_log WHERE type = 'license.created'").query(String.class).list();
    }

    private int count(final String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }
}
