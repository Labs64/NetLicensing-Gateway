package com.labs64.netlicensing.gateway.worker;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.inbox.Inbox;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.sync.GrantSync;

/**
 * Does everything that follows from a saved event, one step after the other on one thread, while this container holds
 * the lease. Every step can be cut off and is then done again. Spring stops the worker before it closes the database.
 */
@Component
public class Worker implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(Worker.class);
    private static final Duration PAUSE = Duration.ofSeconds(5);
    /** Twice as long as a call to NetLicensing can take. */
    private static final Duration LONGEST_STEP = Duration.ofSeconds(60);

    private final String owner;
    private final Inbox inbox;
    private final GrantSync sync;
    private final Ledger ledger;
    private final Lease lease;
    private final Housekeeping housekeeping;
    private final Semaphore work = new Semaphore(0);
    private volatile boolean stopping;
    private volatile Thread thread;
    private boolean retried;
    /** Whether an event was applied since the waiting revocations were last reported. */
    private boolean applied = true;

    @Autowired
    public Worker(final Inbox inbox, final GrantSync sync, final Ledger ledger, final Lease lease,
            final Housekeeping housekeeping, @Value("${gateway.database.url}") final String databaseUrl) {
        // only one process can open the built-in database: after a crash it need not wait for its own lease to run out
        this(databaseUrl.isBlank() ? "built-in" : UUID.randomUUID().toString(), inbox, sync, ledger, lease,
                housekeeping);
    }

    Worker(final String owner, final Inbox inbox, final GrantSync sync, final Ledger ledger, final Lease lease,
            final Housekeeping housekeeping) {
        this.owner = owner;
        this.inbox = inbox;
        this.sync = sync;
        this.ledger = ledger;
        this.lease = lease;
        this.housekeeping = housekeeping;
        inbox.onSaved(this::wake);
        sync.beforeEachCall(this::requireLease);
    }

    /** Ends a pause, because there is something to do. */
    public void wake() {
        work.release();
    }

    @Override
    public void start() {
        stopping = false;
        thread = Thread.ofPlatform().name("worker").daemon().start(this::run);
    }

    /** Returns when the running step is done, which is never interrupted, and the lease is given up. */
    @Override
    public void stop() {
        stopping = true;
        wake();
        try {
            if (thread != null && !thread.join(LONGEST_STEP)) {
                LOG.warn("The worker is still busy; what it does now is done again after the next start.");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return thread != null && thread.isAlive();
    }

    private void run() {
        while (!stopping) {
            if (!survive(() -> lease.acquire(owner, Instant.now()) && step())) {
                pause();
            }
        }
        survive(() -> {
            lease.release(owner);
            return true;
        });
    }

    private interface Step {
        boolean run();
    }

    /** Whatever happens, this thread goes on: without it nothing would be done, and nobody would notice. */
    private static boolean survive(final Step step) {
        try {
            return step.run();
        } catch (final CancellationException e) {
            // the container stops, or another one has the lease
            return false;
        } catch (final Throwable e) {
            // the message may hold anything
            LOG.error("The worker was interrupted and will go on: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Does the next thing there is to do. Events come first, so that a refund counts before more licenses are created.
     *
     * @return false if there is nothing to do for now
     */
    private boolean step() {
        if (!retried) {
            inbox.retryFailed();
            retried = true;
        }
        if (inbox.applyNext()) {
            applied = true;
            return true;
        }
        final Instant now = Instant.now();
        housekeeping.run(now);
        if (sync.syncNext(now)) {
            return true;
        }
        // a refund often arrives right before its order
        if (applied && !inbox.hasNew()) {
            ledger.reportWaiting();
            applied = false;
        }
        return false;
    }

    private void requireLease() {
        if (stopping || !lease.acquire(owner, Instant.now())) {
            throw new CancellationException("the worker has to stop");
        }
    }

    private void pause() {
        try {
            work.tryAcquire(PAUSE.toMillis(), TimeUnit.MILLISECONDS);
            // once is enough, however many events were saved
            work.drainPermits();
        } catch (final InterruptedException e) {
            // nobody interrupts this thread; if it happens all the same, the pause is over
        }
    }
}
