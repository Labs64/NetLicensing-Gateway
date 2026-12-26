package com.labs64.netlicensing.gateway.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

abstract class LeaseTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");

    private DataSource database;
    private Lease lease;

    abstract DataSource database();

    @BeforeEach
    void open() {
        database = database();
        lease = new Lease(database, Duration.ofSeconds(30));
    }

    @Test
    void aSecondOwnerGetsItOnlyAfter60Seconds() {
        assertThat(lease.acquire("a", NOW)).isTrue();
        assertThat(lease.acquire("b", NOW)).isFalse();
        assertThat(lease.acquire("b", NOW.plusSeconds(59))).isFalse();

        assertThat(lease.acquire("b", NOW.plusSeconds(60))).isTrue();

        assertThat(lease.acquire("a", NOW.plusSeconds(61))).as("lost").isFalse();
    }

    @Test
    void itLastsLongerThanACallCanTake() {
        assertThat(new Lease(database, Duration.ofSeconds(5)).length()).isEqualTo(Duration.ofSeconds(60));
        final Lease slow = new Lease(database, Duration.ofSeconds(120));
        assertThat(slow.length()).isEqualTo(Duration.ofSeconds(240));

        slow.acquire("a", NOW);
        assertThat(slow.acquire("b", NOW.plusSeconds(239))).isFalse();
        assertThat(slow.acquire("b", NOW.plusSeconds(240))).isTrue();
    }

    @Test
    void theOwnerRenewsIt() {
        lease.acquire("a", NOW);

        assertThat(lease.acquire("a", NOW.plusSeconds(50))).isTrue();

        assertThat(lease.acquire("b", NOW.plusSeconds(109))).isFalse();
        assertThat(lease.acquire("b", NOW.plusSeconds(110))).isTrue();
    }

    @Test
    void onlyItsOwnerHoldsItAndOnlyIfEnoughOfItIsLeft() {
        assertThat(lease.holds("a", NOW, Duration.ofSeconds(10))).as("nobody has it").isFalse();
        lease.acquire("a", NOW);

        assertThat(lease.holds("a", NOW.plusMillis(49_999), Duration.ofSeconds(10))).isTrue();
        assertThat(lease.holds("a", NOW.plusSeconds(50), Duration.ofSeconds(10))).isFalse();
        assertThat(lease.holds("b", NOW, Duration.ofSeconds(10))).isFalse();

        assertThat(lease.acquire("b", NOW.plusSeconds(60))).as("asking does not renew it").isTrue();
    }

    @Test
    void onlyTheOwnerCanGiveItUp() {
        lease.acquire("a", NOW);

        lease.release("b");
        assertThat(lease.acquire("b", NOW)).isFalse();

        lease.release("a");
        assertThat(lease.acquire("b", NOW)).isTrue();
    }

    @Test
    void ofManyAtOnceOneGetsItNewAndExpired() throws Exception {
        assertThat(atOnce(NOW)).containsOnlyOnce(true);
        assertThat(atOnce(NOW.plusSeconds(60))).containsOnlyOnce(true);
    }

    /** Eight owners that have never held it. */
    private List<Boolean> atOnce(final Instant now) throws Exception {
        final CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            final List<Future<Boolean>> running = new ArrayList<>();
            for (int n = 0; n < 8; n++) {
                final String owner = now + "/" + n;
                running.add(pool.submit(() -> {
                    start.await();
                    return lease.acquire(owner, now);
                }));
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
