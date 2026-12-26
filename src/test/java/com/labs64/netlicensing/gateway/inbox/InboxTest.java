package com.labs64.netlicensing.gateway.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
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
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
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
            return Set.of("known", "purchase", "refund").contains(type);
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
    void aPurchaseAndItsRefundCanHaveOneId() {
        final List<String> applied = new ArrayList<>();
        final JavaSource source = new JavaSource((event, writer) -> {
            applied.add(event.type());
            if (applied.size() == 2) {
                throw new EventFailedException("no");
            }
        });
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        final Event purchase = new Event("o1", "purchase", false, Map.of());
        final Event refund = new Event("o1", "refund", false, Map.of());

        gateway.inbox.save(source, List.of(purchase, refund, purchase, refund));
        gateway.applyAll();
        assertThat(states()).containsExactly("o1 APPLIED", "o1 FAILED");

        // only the failed one of the two is new again
        gateway.inbox.save(source, List.of(purchase, refund));
        assertThat(states()).containsExactly("o1 APPLIED", "o1 NEW");
        gateway.applyAll();
        assertThat(applied).containsExactly("purchase", "refund", "refund");
        assertThat(ledger.problems()).isEmpty();
    }

    @Test
    void aRepetitionWithOtherContentIsAWarning(final CapturedOutput output) {
        final JavaSource source = new JavaSource((event, writer) -> {
        });
        final Inbox inbox = new ExampleInbox(database, "", source).inbox;
        final Map<String, Object> content = new LinkedHashMap<>(Map.of("a", 1));
        content.put("b", "secret");
        final Map<String, Object> reordered = new LinkedHashMap<>(Map.of("b", "secret"));
        reordered.put("a", 1);
        inbox.save(source, List.of(new Event("e1", "known", false, content)));

        inbox.save(source, List.of(new Event("e1", "known", false, reordered)));
        assertThat(warnings(output)).isEmpty();

        inbox.save(source, List.of(new Event("e1", "known", false, Map.of("a", 2, "b", "secret"))));
        assertThat(warnings(output)).singleElement().asString().contains("source=java", "event=e1", "type=known",
                "other content");

        jdbc.sql("UPDATE event SET content = NULL").update();
        inbox.save(source, List.of(new Event("e1", "known", false, Map.of("a", 3))));
        assertThat(warnings(output)).as("nothing to compare with").hasSize(1);
        assertThat(output.getAll()).doesNotContain("secret");
    }

    private static List<String> warnings(final CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("WARN") && line.contains("event=e1")).toList();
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

    /** For example a test order that is sent again after the settings allow them. */
    @Test
    void anIgnoredEventIsAppliedOnceItIsWanted() {
        final JavaSource source = new JavaSource((event, writer) -> {
        });
        final Inbox inbox = new ExampleInbox(database, "", source).inbox;
        final Event unwanted = new Event("e1", "known", true, Map.of("a", 1));
        inbox.save(source, List.of(unwanted));
        inbox.save(source, List.of(unwanted));
        assertThat(states()).containsExactly("e1 IGNORED");

        inbox.save(source, List.of(known("e1")));
        assertThat(states()).containsExactly("e1 NEW");
        assertThat(jdbc.sql("SELECT content FROM event").query(String.class).single()).isNotNull();
        inbox.applyNext();
        assertThat(states()).containsExactly("e1 APPLIED");

        inbox.save(source, List.of(unwanted));
        assertThat(states()).containsExactly("e1 APPLIED");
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

    @Test
    void theLongestIdAndTypeFitTheIndex() {
        final JavaSource source = new JavaSource((event, writer) -> {
        });
        final Inbox inbox = new ExampleInbox(database, "", source).inbox;
        // three bytes each, and random so that they cannot be compressed
        final Random random = new Random(1);
        final String text = random.ints(701, 0x4E00, 0x9FFF).collect(StringBuilder::new,
                StringBuilder::appendCodePoint, StringBuilder::append).toString();

        inbox.save(source, List.of(new Event(text.substring(0, 500), text.substring(500, 700), false, Map.of())));

        assertThat(count("event")).isEqualTo(1);
        assertThatThrownBy(() -> inbox.save(source, List.of(new Event("e1", text.substring(500), false, Map.of()))))
                .isInstanceOf(IllegalArgumentException.class);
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

    @Test
    void anErrorFailsTheEventAndHoldsUpNothing(final CapturedOutput output) {
        final JavaSource source = new JavaSource((event, writer) -> {
            if ("e1".equals(event.id())) {
                throw new StackOverflowError("secret");
            }
        });
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        gateway.inbox.save(source, List.of(known("e1"), known("e2")));

        gateway.applyAll();

        assertThat(states()).containsExactly("e1 FAILED", "e2 APPLIED");
        assertThat(jdbc.sql("SELECT number FROM customer").query(String.class).list()).containsExactly("e2");
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.reference()).isEqualTo("e1");
            assertThat(problem.reason()).isEqualTo("StackOverflowError");
        });
        assertThat(gateway.inbox.hasNew()).isFalse();
        assertThat(output.getAll()).contains("StackOverflowError").doesNotContain("secret");
        assertThat(gateway.inbox.dismiss(gateway.inbox.find("e1").getFirst())).isTrue();
        assertThat(ledger.problems()).isEmpty();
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

    @Test
    void anEventThatStaysImpossibleToApplyIsReportedAndHoldsUpNothing() {
        final boolean[] broken = { true };
        final JavaSource source = new JavaSource((event, writer) -> {
            if (broken[0] && "e1".equals(event.id())) {
                throw new UncategorizedSQLException("task", "sql", new SQLException("secret"));
            }
        });
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        gateway.inbox.save(source, List.of(known("e1")));
        for (int round = 1; round <= 4; round++) {
            gateway.applyAll();
        }
        assertThat(ledger.problems()).isEmpty();
        assertThat(gateway.inbox.hasNew()).isTrue();

        gateway.applyAll();
        assertThat(states()).containsExactly("e1 NEW");
        assertThat(gateway.inbox.hasNew()).as("something others should wait for").isFalse();
        assertThat(ledger.problems()).singleElement().satisfies(problem -> {
            assertThat(problem.kind()).isEqualTo("event");
            assertThat(problem.reference()).isEqualTo("e1");
            assertThat(problem.reason()).isEqualTo("cannot be applied, will be tried again");
        });
        assertThat(secondsToNextAttempt()).isBetween(50L, 60L);
        assertThat(gateway.inbox.applyNext()).as("not in every round").isFalse();

        nextAttemptIsNow();
        gateway.applyAll();
        assertThat(secondsToNextAttempt()).isBetween(110L, 120L);
        assertThat(ledger.problems()).hasSize(1);
        assertThat(count("change_log")).isEqualTo(1);

        broken[0] = false;
        nextAttemptIsNow();
        gateway.applyAll();
        assertThat(states()).containsExactly("e1 APPLIED");
        assertThat(ledger.problems()).isEmpty();
        assertThat(count("event_retry")).isZero();
    }

    @Test
    void aRestartTriesAnEventAtOnceThatWaitedForItsNextAttempt() {
        final boolean[] broken = { true };
        final ExampleInbox gateway = waiting(broken);
        broken[0] = false;

        gateway.inbox.retryFailed();
        gateway.applyAll();

        assertThat(states()).containsExactly("e1 APPLIED");
        assertThat(count("event_retry")).isZero();
    }

    @Test
    void aRepetitionTriesAnEventAtOnceThatWaitsForItsNextAttempt() {
        final boolean[] broken = { true };
        final ExampleInbox gateway = waiting(broken);
        broken[0] = false;

        gateway.inbox.save(brokenSource(broken), List.of(known("e1")));
        gateway.applyAll();

        assertThat(states()).containsExactly("e1 APPLIED");
        assertThat(count("event_retry")).isZero();
    }

    private static JavaSource brokenSource(final boolean[] broken) {
        return new JavaSource((event, writer) -> {
            if (broken[0]) {
                throw new UncategorizedSQLException("task", "sql", new SQLException("secret"));
            }
        });
    }

    /** An inbox whose event e1 has failed so often that it is tried again only after a while. */
    private ExampleInbox waiting(final boolean[] broken) {
        final JavaSource source = brokenSource(broken);
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        gateway.inbox.save(source, List.of(known("e1")));
        for (int round = 1; round <= 5; round++) {
            gateway.applyAll();
        }
        assertThat(secondsToNextAttempt()).isPositive();
        return gateway;
    }

    private void nextAttemptIsNow() {
        jdbc.sql("UPDATE event_retry SET next_attempt_at = CURRENT_TIMESTAMP").update();
    }

    private long secondsToNextAttempt() {
        return Duration.between(Instant.now(), jdbc.sql("SELECT next_attempt_at FROM event_retry")
                .query(OffsetDateTime.class).single().toInstant()).toSeconds();
    }

    @Test
    void anEventLockedForGoodIsReportedToo() {
        shop.buy("o1", "a", 1);
        shop.buy("o2", "a", 1);

        new TransactionTemplate(new DataSourceTransactionManager(database)).executeWithoutResult(status -> {
            jdbc.sql("SELECT id FROM event WHERE event_id = 'purchase-o1-a' FOR UPDATE").query(Long.class).single();
            CompletableFuture.runAsync(() -> {
                for (int round = 1; round <= 5; round++) {
                    shop.applyAll();
                }
            }).join();
            assertThat(ledger.problems()).extracting(Problem::reference).containsExactly("purchase-o1-a");
        });

        assertThat(states()).containsExactly("purchase-o1-a NEW", "purchase-o2-a APPLIED");
    }

    // an operator dismisses an event that the worker is trying

    @Test
    void anEventDismissedRightAfterItsAttemptFailedIsNotReportedAgain() {
        final boolean[] lastAttempt = { false };
        final boolean[] dismissNow = { false };
        final JavaSource source = new JavaSource((event, writer) -> {
            dismissNow[0] = lastAttempt[0];
            throw new UncategorizedSQLException("task", "sql", new SQLException("secret"));
        });
        final Inbox operator = new ExampleInbox(database, "", source).inbox;
        final DataSource storage = new DelegatingDataSource(database) {
            /** The first one after the failure is there to record it: the dismissal comes just before. */
            @Override
            public Connection getConnection() throws SQLException {
                if (dismissNow[0]) {
                    dismissNow[0] = false;
                    assertThat(CompletableFuture.supplyAsync(
                            () -> operator.dismiss(operator.find("e1").getFirst())).join()).isTrue();
                }
                return super.getConnection();
            }
        };
        final Inbox worker = new ExampleInbox(storage, "", source).inbox;
        worker.save(source, List.of(known("e1")));
        for (int round = 1; round <= 5; round++) {
            while (worker.applyNext()) {
                // until the end of the round
            }
        }

        nextAttemptIsNow();
        lastAttempt[0] = true;
        worker.applyNext();

        assertDismissed();
    }

    /** Its lock may be that of an operator who is dismissing it. */
    @Test
    void anEventWhoseAttemptEndsDuringItsDismissalIsNotReportedAgain() {
        final ExampleInbox gateway = waiting(new boolean[] { true });
        nextAttemptIsNow();

        new TransactionTemplate(new DataSourceTransactionManager(database)).executeWithoutResult(status -> {
            jdbc.sql("SELECT id FROM event WHERE event_id = 'e1' FOR UPDATE").query(Long.class).single();
            CompletableFuture.runAsync(gateway::applyAll).join();
            assertThat(gateway.inbox.dismiss(gateway.inbox.find("e1").getFirst())).isTrue();
        });

        assertDismissed();
    }

    @Test
    void anEventWhoseDismissalIsNotCommittedYetIsNotReportedAgain() {
        final ExampleInbox gateway = waiting(new boolean[] { true });
        nextAttemptIsNow();

        new TransactionTemplate(new DataSourceTransactionManager(database)).executeWithoutResult(status -> {
            assertThat(gateway.inbox.dismiss(gateway.inbox.find("e1").getFirst())).isTrue();
            // the lock ends this attempt, and the next round would try again
            assertThatThrownBy(() -> CompletableFuture.runAsync(gateway::applyAll).join())
                    .hasCauseInstanceOf(TransientDataAccessException.class);
        });
        gateway.applyAll();

        assertDismissed();
    }

    private void assertDismissed() {
        assertThat(states()).containsExactly("e1 DISMISSED");
        assertThat(ledger.problems()).isEmpty();
        assertThat(count("event_retry")).isZero();
        assertThat(count("change_log")).isEqualTo(1);
    }

    // dismissed problems of events that were applied

    @Test
    void aDismissedClashIsReportedAnewByTheNextEventButNotByTheSameOne() {
        final JavaSource source = new JavaSource((event, writer) -> {
            writer.link("java", "owner", "crm", "77");
            writer.link("java", "c1", "crm", "77");
        });
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        gateway.inbox.save(source, List.of(known("e1")));
        gateway.applyAll();
        ledger.dismiss(ledger.problems().getFirst());

        gateway.inbox.save(source, List.of(known("e1")));
        gateway.inbox.retryAll();
        gateway.inbox.retryFailed();
        gateway.applyAll();
        assertThat(ledger.problems()).isEmpty();
        assertThat(count("change_log")).isEqualTo(1);

        gateway.inbox.save(source, List.of(known("e2")));
        gateway.applyAll();
        assertThat(ledger.problems()).extracting(Problem::kind).containsExactly("link");
        assertThat(count("change_log")).isEqualTo(2);
    }

    @Test
    void anOutageDoesNotCountAgainstAnEvent() {
        final boolean[] down = { false };
        final DataSource storage = new DelegatingDataSource(database) {
            @Override
            public Connection getConnection() throws SQLException {
                if (down[0]) {
                    throw new SQLException("down");
                }
                return super.getConnection();
            }
        };
        final JavaSource goesDown = new JavaSource((event, writer) -> {
            down[0] = true;
            throw new DataAccessResourceFailureException("down");
        });
        final Inbox inbox = new ExampleInbox(storage, "", goesDown).inbox;
        inbox.save(goesDown, List.of(known("e1")));

        for (int round = 1; round <= 6; round++) {
            assertThatThrownBy(inbox::applyNext).isInstanceOf(CannotCreateTransactionException.class);
            down[0] = false;
            assertThat(inbox.applyNext()).as("end of the round").isFalse();
        }

        assertThat(count("event_retry")).isZero();
        assertThat(ledger.problems()).isEmpty();
        assertThat(states()).containsExactly("e1 NEW");
    }

    /** PostgreSQL reports it like an outage; the built-in database takes such a value. */
    @Test
    void aValueTooLargeForAnIndexNeverStaysNew() {
        final String key = new Random(1).ints(10_000, 'a', 'z').collect(StringBuilder::new,
                StringBuilder::appendCodePoint, StringBuilder::append).toString();
        final JavaSource source = new JavaSource((event, writer) -> writer.claim("java", key, "o1"));
        final ExampleInbox gateway = new ExampleInbox(database, "", source);
        gateway.inbox.save(source, List.of(known("e1")));

        gateway.applyAll();

        assertThat(states()).singleElement().isIn("e1 APPLIED", "e1 FAILED");
        assertThat(ledger.problems()).extracting(Problem::reason).allMatch("a value is too large"::equals);
        assertThat(ledger.problems()).hasSize(states().contains("e1 FAILED") ? 1 : 0);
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
