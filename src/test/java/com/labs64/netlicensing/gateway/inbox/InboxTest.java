package com.labs64.netlicensing.gateway.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.ledger.LedgerWriter;
import com.labs64.netlicensing.gateway.ledger.Problem;
import com.labs64.netlicensing.gateway.ledger.RevocationRequest;
import com.labs64.netlicensing.gateway.ledger.RevocationRequest.Report;

@ExtendWith(OutputCaptureExtension.class)
abstract class InboxTest {

    /** Records the customer named by the event before it does what the test wants. */
    private static final class JavaSource implements EventSource {

        private final BiConsumer<Event, LedgerWriter> work;

        JavaSource(final BiConsumer<Event, LedgerWriter> work) {
            this.work = work;
        }

        @Override
        public String name() {
            return "java";
        }

        @Override
        public boolean verify(final byte[] body, final UnaryOperator<String> header) {
            return true;
        }

        @Override
        public List<Event> parse(final byte[] body) {
            return List.of();
        }

        @Override
        public boolean handles(final String type) {
            return "known".equals(type);
        }

        @Override
        public void apply(final Event event, final LedgerWriter ledger) {
            ledger.customer("java", "P1", event.id(), null, Map.of());
            work.accept(event, ledger);
        }
    }

    private DataSource database;
    private JdbcClient jdbc;
    private Ledger ledger;
    private ExampleInbox shop;

    abstract DataSource database();

    @BeforeEach
    void open() {
        database = database();
        jdbc = JdbcClient.create(database);
        ledger = new Ledger(database);
        shop = new ExampleInbox(database, "a=E1");
    }

    // saving

    @Test
    void aRepeatedIdChangesNothing() {
        shop.buy("o1", "a", 2);
        shop.buy("o1", "a", 3);
        assertThat(count("event")).isEqualTo(1);
        shop.applyAll();

        shop.buy("o1", "a", 3);

        assertThat(states()).containsExactly("purchase-o1-a APPLIED");
        assertThat(shop.inbox.applyNext()).isFalse();
        assertThat(bought()).containsExactly("o1-a 2");
    }

    @Test
    void anOrderAndItsRefundAreTwoEvents() {
        shop.buy("o1", "a", 2);
        shop.refund("o1", "a");
        shop.applyAll();

        assertThat(states()).containsExactly("purchase-o1-a APPLIED", "refund-o1-a APPLIED");
        assertThat(count("revocation")).isEqualTo(1);
    }

    @Test
    void aRepeatedIdOfAFailedEventIsNewAgainWithItsNewContent() {
        shop.receive("event=purchase&customer_id=c1&order_id=o1&product=a&quantity=none");
        shop.applyAll();
        assertThat(states()).containsExactly("purchase-o1-a FAILED");

        shop.buy("o1", "a", 2);

        assertThat(states()).containsExactly("purchase-o1-a NEW");
        assertThat(jdbc.sql("SELECT reason FROM event").query().singleRow()).containsEntry("reason", null);
        shop.applyAll();
        assertThat(states()).containsExactly("purchase-o1-a APPLIED");
        assertThat(bought()).containsExactly("o1-a 2");
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void aRepeatedIdOfADismissedEventStaysDismissed() {
        shop.buy("o1", "unmapped", 1);
        shop.applyAll();
        jdbc.sql("UPDATE event SET state = 'DISMISSED'").update();

        shop.buy("o1", "unmapped", 1);
        shop.inbox.retryFailed();

        assertThat(states()).containsExactly("purchase-o1-unmapped DISMISSED");
        assertThat(shop.inbox.applyNext()).isFalse();
    }

    @Test
    void aFailedEventThatIsNowSkippedIsDoneWith() {
        final JavaSource source = new JavaSource((event, writer) -> {
            throw new EventFailedException("no");
        });
        final Inbox inbox = new ExampleInbox(database, "", source).inbox;
        inbox.save(source, List.of(known("e1")));
        inbox.applyNext();
        assertThat(ledger.problems()).hasSize(1);

        inbox.save(source, List.of(new Event("e1", "known", true, Map.of("a", 1))));

        assertThat(jdbc.sql("SELECT state, reason, content FROM event").query().singleRow())
                .containsEntry("state", "IGNORED").containsEntry("reason", null).containsEntry("content", null);
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void ofManySavingOneEventOneIsStored() throws Exception {
        final CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            final List<Future<?>> running = new ArrayList<>();
            for (int thread = 0; thread < 8; thread++) {
                running.add(pool.submit(() -> {
                    start.await();
                    shop.buy("o1", "a", 1);
                    return null;
                }));
            }
            start.countDown();
            for (final Future<?> saved : running) {
                saved.get();
            }
        }

        assertThat(states()).containsExactly("purchase-o1-a NEW");
    }

    @Test
    void skippedAndUnhandledTypesAreIgnoredWithoutTheirContent() {
        final JavaSource source = new JavaSource((event, writer) -> {
        });
        final Inbox inbox = new ExampleInbox(database, "", source).inbox;

        inbox.save(source, List.of(new Event("e1", "known", true, Map.of("a", 1)),
                new Event("e2", "other", false, Map.of("a", 1)), known("e3")));

        assertThat(states()).containsExactly("e1 IGNORED", "e2 IGNORED", "e3 NEW");
        assertThat(jdbc.sql("SELECT event_id FROM event WHERE content IS NULL ORDER BY id").query(String.class)
                .list()).containsExactly("e1", "e2");
    }

    @ParameterizedTest
    @ValueSource(strings = { "long", "a\0b" })
    void anUnusableIdSavesNothingOfTheRequest(final String id) {
        final JavaSource source = new JavaSource((event, writer) -> {
        });
        final Inbox inbox = new ExampleInbox(database, "", source).inbox;
        final Event unusable = known("long".equals(id) ? "x".repeat(501) : id);

        assertThatThrownBy(() -> inbox.save(source, List.of(known("e1"), unusable)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(count("event")).isZero();

        inbox.save(source, List.of(known("x".repeat(500))));
        assertThat(count("event")).isEqualTo(1);
    }

    @Test
    void theListenerFindsWhatWasSaved() {
        final List<Integer> found = new ArrayList<>();
        // on another thread, which sees only what is committed
        shop.inbox.onSaved(() -> found.add(CompletableFuture.supplyAsync(() -> count("event")).join()));

        shop.buy("o1", "a", 1);

        assertThat(found).containsExactly(1);
    }

    // applying

    @Test
    void anEventIsAppliedWithTheContentItWasSavedWith() {
        final Map<String, Object> content = new HashMap<>();
        content.put("text", "J\u00f6rg \ud83d\ude00 cut \ud83d");
        content.put("int", 1);
        content.put("long", 12345678901L);
        content.put("double", 1.5);
        content.put("null", null);
        content.put("nested", Map.of("list", Arrays.asList(true, null, "x")));
        final List<Map<String, Object>> seen = new ArrayList<>();
        final JavaSource source = new JavaSource((event, writer) -> seen.add(event.raw()));
        final Inbox inbox = new ExampleInbox(database, "", source).inbox;

        inbox.save(source, List.of(new Event("e1", "known", false, content)));
        assertThat(inbox.applyNext()).isTrue();

        assertThat(seen).containsExactly(content);
    }

    @Test
    void theGrantsOfAnEventAreRemembered() {
        shop.buy("o1", "a", 1);
        shop.applyAll();

        assertThat(jdbc.sql("SELECT e.event_id || ' ' || g.grant_number FROM event_grant g JOIN event e "
                + "ON e.id = g.event_row").query(String.class).list()).containsExactly("purchase-o1-a o1-a");
        assertThat(jdbc.sql("SELECT applied_at FROM event").query().singleRow().get("applied_at")).isNotNull();
    }

    @Test
    void aFailingEventLeavesNothingBehindAndTheNextIsApplied() {
        shop.receive("event=purchase&customer_id=c-failed&order_id=o1&product=unmapped");
        shop.buy("o2", "a", 1);

        shop.applyAll();

        assertThat(states()).containsExactly("purchase-o1-unmapped FAILED", "purchase-o2-a APPLIED");
        assertThat(jdbc.sql("SELECT reason, applied_at FROM event ORDER BY id LIMIT 1").query().singleRow())
                .containsEntry("reason", "unmapped product unmapped").containsEntry("applied_at", null);
        assertThat(jdbc.sql("SELECT number FROM customer").query(String.class).list()).containsExactly("c1");
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.kind()).isEqualTo("event");
            assertThat(problem.source()).isEqualTo("example");
            assertThat(problem.reference()).isEqualTo("purchase-o1-unmapped");
            assertThat(problem.reason()).isEqualTo("unmapped product unmapped");
        });
        assertThat(count("change_log")).as("others are told").isEqualTo(1);
    }

    @Test
    void theSameIdOfTwoSourcesIsTwoProblems() {
        final JavaSource source = new JavaSource((event, writer) -> {
            throw new EventFailedException("no");
        });
        final ExampleInbox both = new ExampleInbox(database, "", source);
        both.buy("o1", "a", 1);
        both.inbox.save(source, List.of(known("purchase-o1-a")));

        both.applyAll();

        assertThat(ledger.problems()).extracting(Problem::source).containsExactlyInAnyOrder("example", "java");
    }

    @Test
    void retryingAppliesAnEventWhoseProductIsMappedNow() {
        shop.buy("o1", "b", 1);
        shop.applyAll();
        assertThat(shop.inbox.applyNext()).as("not tried again by itself").isFalse();

        final ExampleInbox fixed = new ExampleInbox(database, "a=E1,b=E2");
        fixed.inbox.retryFailed();
        fixed.applyAll();

        assertThat(states()).containsExactly("purchase-o1-b APPLIED");
        assertThat(bought()).containsExactly("o1-b 1");
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void anEventThatFailsAgainIsNotAnnouncedAgain() {
        shop.buy("o1", "b", 1);
        shop.applyAll();

        shop.inbox.retryFailed();
        shop.applyAll();

        assertThat(states()).containsExactly("purchase-o1-b FAILED");
        assertThat(ledger.problems()).hasSize(1);
        assertThat(count("change_log")).isEqualTo(1);
    }

    @Test
    void anEventBehindALockIsTriedAgainAndHoldsUpNoOther() {
        shop.buy("o1", "a", 1);
        shop.buy("o2", "a", 1);
        // locks what the first event has to write
        ledger.revoke(new RevocationRequest("example", "o1-a", "a", "r1", 1,
                Report.NEVER, null, null));
        new TransactionTemplate(new DataSourceTransactionManager(database)).executeWithoutResult(status -> {
            jdbc.sql("SELECT source FROM grant_lock WHERE grant_number = 'o1-a' FOR UPDATE").query(String.class)
                    .single();
            // on another thread, as this one is part of the transaction
            CompletableFuture.runAsync(shop::applyAll).join();
        });

        assertThat(states()).containsExactly("purchase-o1-a NEW", "purchase-o2-a APPLIED");
        assertThat(shop.inbox.hasNew()).isTrue();
        assertThat(ledger.problems()).isEmpty();

        shop.applyAll();
        assertThat(states()).containsExactly("purchase-o1-a APPLIED", "purchase-o2-a APPLIED");
        assertThat(shop.inbox.hasNew()).isFalse();
    }

    static List<RuntimeException> notTheFaultOfTheEvent() {
        return List.of(new CannotAcquireLockException("secret"), new QueryTimeoutException("secret"),
                new DataAccessResourceFailureException("secret"), new CannotCreateTransactionException("secret"),
                new UncategorizedSQLException("task", "sql", new SQLException("secret")));
    }

    @ParameterizedTest
    @MethodSource("notTheFaultOfTheEvent")
    void anOutageIsNotAFailedEvent(final RuntimeException outage, final CapturedOutput output) {
        final List<RuntimeException> failures = new ArrayList<>(List.of(outage));
        final JavaSource source = new JavaSource((event, writer) -> {
            if (!failures.isEmpty()) {
                throw failures.removeFirst();
            }
        });
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        gateway.inbox.save(source, List.of(known("e1")));

        gateway.applyAll();

        assertThat(states()).containsExactly("e1 NEW");
        assertThat(count("customer")).isZero();
        assertThat(ledger.problems()).isEmpty();
        assertThat(output.getAll()).contains(outage.getClass().getSimpleName()).doesNotContain("secret");
        gateway.applyAll();
        assertThat(states()).containsExactly("e1 APPLIED");
    }

    @ParameterizedTest
    @ValueSource(classes = { DataIntegrityViolationException.class, IllegalStateException.class })
    void anyOtherErrorFailsTheEventWithoutItsMessage(final Class<? extends RuntimeException> type,
            final CapturedOutput output) throws Exception {
        final RuntimeException error = type.getConstructor(String.class).newInstance("secret");
        final JavaSource source = new JavaSource((event, writer) -> {
            throw error;
        });
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        gateway.inbox.save(source, List.of(known("e1")));

        gateway.applyAll();

        assertThat(states()).containsExactly("e1 FAILED");
        assertThat(ledger.problems()).extracting(Problem::reason).containsExactly(type.getSimpleName());
        assertThat(output.getAll()).doesNotContain("secret");
    }

    @Test
    void anEventWhoseSourceHidesAnErrorOfTheLedgerFails() {
        final JavaSource source = new JavaSource((event, writer) -> {
            try {
                writer.setProperty("java", null, "a", "1");
            } catch (final DataIntegrityViolationException e) {
                // goes on, although the transaction cannot be completed any more
            }
        });
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        gateway.inbox.save(source, List.of(known("e1")));

        gateway.applyAll();

        assertThat(states()).containsExactly("e1 FAILED");
        assertThat(count("customer")).isZero();
    }

    @Test
    void anEventWithoutItsSourceWaitsForAStartThatHasIt() {
        final JavaSource source = new JavaSource((event, writer) -> {
        });
        new ExampleInbox(database, "a=E1", source).inbox.save(source, List.of(known("e1")));
        shop.buy("o1", "a", 1);

        shop.applyAll();
        shop.applyAll();

        assertThat(states()).containsExactly("e1 NEW", "purchase-o1-a APPLIED");
        assertThat(shop.inbox.hasNew()).as("something to apply").isFalse();
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.kind()).isEqualTo("event");
            assertThat(problem.source()).isEqualTo("java");
            assertThat(problem.reference()).isEqualTo("e1");
            assertThat(problem.reason()).isEqualTo("source not configured");
        });
        assertThat(count("change_log")).isEqualTo(1);

        final ExampleInbox configured = new ExampleInbox(database, "a=E1", source);
        configured.inbox.retryFailed();
        configured.applyAll();
        assertThat(states()).containsExactly("e1 APPLIED", "purchase-o1-a APPLIED");
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void anAddressIsNeitherLoggedNorReported(final CapturedOutput output) {
        final JavaSource source = new JavaSource((event, writer) -> {
            throw new EventFailedException("bad jane@x.test");
        });
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        gateway.inbox.save(source, List.of(known("jane@x.test"), known("jane@x.test"),
                new Event("jane@y.test", "jane@x.test", false, Map.of())));

        gateway.applyAll();

        assertThat(output.getAll()).contains("ignored", "failed").doesNotContain("jane");
        assertThat(jdbc.sql("SELECT reason FROM event WHERE state = 'FAILED'").query(String.class).single())
                .isEqualTo("***");
        assertThat(ledger.problems()).singleElement().asString().contains("reference=***", "reason=***");
    }

    private static Event known(final String id) {
        return new Event(id, "known", false, Map.of());
    }

    private List<String> states() {
        return jdbc.sql("SELECT event_id || ' ' || state FROM event ORDER BY id").query(String.class).list();
    }

    private List<String> bought() {
        return jdbc.sql("SELECT number || ' ' || bought FROM license_grant ORDER BY id").query(String.class).list();
    }

    private int count(final String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }
}
