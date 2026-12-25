package com.labs64.netlicensing.gateway.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.labs64.netlicensing.gateway.inbox.ExampleInbox;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.out.FakeTarget;

@ExtendWith(OutputCaptureExtension.class)
abstract class HousekeepingTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
    private static final Instant EXPIRED = NOW.minus(Duration.ofDays(30));
    private static final Instant KEPT = EXPIRED.plusSeconds(1);

    private DataSource database;
    private JdbcClient jdbc;
    private Housekeeping housekeeping;

    abstract DataSource database();

    @BeforeEach
    void open() {
        database = database();
        jdbc = JdbcClient.create(database);
        housekeeping = housekeeping(30);
    }

    private Housekeeping housekeeping(final int retentionDays) {
        return new Housekeeping(new ExampleInbox(database, "").inbox, new Ledger(database),
                FakeTarget.outbox(database, new FakeTarget("t0"), new FakeTarget("t1")), retentionDays);
    }

    @Test
    void theContentOfAnAppliedEventIsDeletedAfter30Days() {
        event("old", "APPLIED", EXPIRED);
        event("recent", "APPLIED", KEPT);
        event("dismissed", "DISMISSED", null);
        event("failed", "FAILED", null);
        event("new", "NEW", null);

        housekeeping.run(NOW);

        assertThat(jdbc.sql("SELECT event_id FROM event WHERE content IS NULL ORDER BY id").query(String.class)
                .list()).containsExactly("old", "dismissed");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM event").query(Integer.class).single()).isEqualTo(5);
    }

    @Test
    void theNumberOfDaysCanBeSet() {
        event("old", "APPLIED", NOW.minus(Duration.ofDays(2)));
        event("recent", "APPLIED", NOW.minus(Duration.ofDays(1)));

        housekeeping(2).run(NOW);

        assertThat(jdbc.sql("SELECT event_id FROM event WHERE content IS NULL").query(String.class).list())
                .containsExactly("old");
    }

    /** Zero would delete events before anybody can look into them. */
    @ParameterizedTest
    @ValueSource(ints = { 0, -1 })
    void lessThanADayStopsTheStart(final int days) {
        assertThatThrownBy(() -> housekeeping(days)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("GATEWAY_EVENT_RETENTION must be at least 1 day");
    }

    @Test
    void deliveredChangesAreDeletedWithTheirDeliveries() {
        change(1, EXPIRED, true, "DONE", "DISMISSED");
        change(2, EXPIRED, true);
        change(3, KEPT, true, "DONE");
        change(4, EXPIRED, true, "DONE", "WAITING");
        change(5, EXPIRED, true, "FAILED");
        change(6, EXPIRED, false);

        housekeeping.run(NOW);

        assertThat(jdbc.sql("SELECT seq FROM change_log ORDER BY seq").query(Integer.class).list())
                .containsExactly(3, 4, 5, 6);
        assertThat(jdbc.sql("SELECT change_seq FROM delivery ORDER BY change_seq, target").query(Integer.class)
                .list()).containsExactly(3, 4, 4, 5);
    }

    @Test
    void aDeliveryToATargetThatIsGoneBlocksNothingForEver() {
        change(1, NOW.minus(Duration.ofDays(6)), true);
        change(2, EXPIRED, true);
        jdbc.sql("INSERT INTO delivery (change_seq, target, state) VALUES (1, 'gone', 'WAITING')").update();
        jdbc.sql("INSERT INTO delivery (change_seq, target, state) VALUES (2, 'gone', 'WAITING')").update();

        housekeeping.run(NOW);

        assertThat(jdbc.sql("SELECT state FROM delivery ORDER BY change_seq").query(String.class).list())
                .containsExactly("WAITING", "FAILED");
        assertThat(new Ledger(database).problems()).extracting(Problem::kind).containsExactly("delivery");
    }

    @Test
    void openProblemsAreSummedUpOncePerHour(final CapturedOutput output) {
        final Ledger ledger = new Ledger(database);
        ledger.report(new Problem("k-secret-1", "event", "s", "e-secret", "r-secret"), false);
        ledger.report(new Problem("k-secret-2", "event", "s", "e-secret", "r-secret"), false);
        ledger.report(new Problem("k-secret-3", "sync", "s", "e-secret", "r-secret"), false);
        ledger.report(new Problem("k-secret-4", "sync", "s", "e-secret", "r-secret"), false);
        jdbc.sql("UPDATE problem SET dismissed = TRUE WHERE problem_key = 'k-secret-4'").update();

        housekeeping.run(NOW);
        housekeeping.run(NOW.plusSeconds(3599));
        assertThat(summaries(output)).singleElement().asString().contains("ERROR", "3", "event=2", "sync=1")
                .doesNotContain("secret");

        housekeeping.run(NOW.plusSeconds(3600));
        assertThat(summaries(output)).hasSize(2);

        jdbc.sql("DELETE FROM problem").update();
        housekeeping.run(NOW.plusSeconds(7200));
        assertThat(summaries(output)).hasSize(2);
    }

    private static List<String> summaries(final CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("need attention")).toList();
    }

    private void event(final String id, final String state, final Instant applied) {
        jdbc.sql("""
                INSERT INTO event (source, event_id, type, state, content, received_at, applied_at)
                VALUES ('s', ?, 't', ?, '{}', ?, ?)
                """).params(id, state, EXPIRED.atOffset(ZoneOffset.UTC),
                        applied == null ? null : applied.atOffset(ZoneOffset.UTC)).update();
    }

    private void change(final int seq, final Instant at, final boolean dispatched, final String... deliveries) {
        jdbc.sql("""
                INSERT INTO change_log (seq, id, type, fields, created_at, dispatched) VALUES (?, ?, 't', '{}', ?, ?)
                """).params(seq, "c" + seq, at.atOffset(ZoneOffset.UTC), dispatched).update();
        for (int target = 0; target < deliveries.length; target++) {
            jdbc.sql("INSERT INTO delivery (change_seq, target, state) VALUES (?, ?, ?)")
                    .params(seq, "t" + target, deliveries[target]).update();
        }
    }
}
