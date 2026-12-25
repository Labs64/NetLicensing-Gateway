package com.labs64.netlicensing.gateway.worker;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.inbox.Inbox;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.out.ChangeTarget;
import com.labs64.netlicensing.gateway.out.Outbox;
import com.labs64.netlicensing.gateway.sync.GrantSync;

/**
 * Does everything that follows from a saved event, one step after the other on one thread, while this container holds
 * the lease. Only the deliveries to other systems run apart from it, under the same lease. Every step can be cut off
 * and is then done again. Spring stops the worker before it closes the database.
 */
@Component
public class Worker implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(Worker.class);
    private static final Duration PAUSE = Duration.ofSeconds(5);

    private final String owner;
    private final Inbox inbox;
    private final GrantSync sync;
    private final Ledger ledger;
    private final Outbox outbox;
    private final Lease lease;
    private final Housekeeping housekeeping;
    private final Deliveries deliveries;
    private final Duration deliveryTimeout;
    private final Semaphore work = new Semaphore(0);
    private volatile boolean stopping;
    private volatile Thread thread;
    private boolean retried;
    /** Whether an event was applied or licenses were looked up since the waiting revocations were last reported. */
    private boolean waitingChanged = true;

    @Autowired
    public Worker(final Inbox inbox, final GrantSync sync, final Ledger ledger, final Outbox outbox,
            final Lease lease, final Housekeeping housekeeping,
            @Value("${gateway.database.url}") final String databaseUrl) {
        // only one process can open the built-in database: after a crash it need not wait for its own lease to run out
        this(databaseUrl.isBlank() ? "built-in" : UUID.randomUUID().toString(), inbox, sync, ledger, outbox,
                lease, housekeeping, ChangeTarget.TIMEOUT);
    }

    /** @param deliveryTimeout how long a stop waits for running deliveries */
    Worker(final String owner, final Inbox inbox, final GrantSync sync, final Ledger ledger, final Outbox outbox,
            final Lease lease, final Housekeeping housekeeping, final Duration deliveryTimeout) {
        this.owner = owner;
        this.inbox = inbox;
        this.sync = sync;
        this.ledger = ledger;
        this.outbox = outbox;
        this.lease = lease;
        this.housekeeping = housekeeping;
        this.deliveryTimeout = deliveryTimeout;
        this.deliveries = new Deliveries(outbox,
                () -> lease.holds(owner, Instant.now(), ChangeTarget.TIMEOUT), () -> stopping);
        inbox.onSaved(this::wake);
        sync.beforeEachCall(this::requireLease);
        outbox.onDispatched(deliveries::wake);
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

    /**
     * Returns when the running step is done, which is never interrupted, and the lease is given up. Running deliveries
     * get no longer than one may take.
     */
    @Override
    public void stop() {
        stopping = true;
        wake();
        try {
            if (thread != null && !thread.join(lease.length())) {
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
            if (!survive("The worker", () -> lease.acquire(owner, Instant.now()) && step())) {
                pause(work);
            }
        }
        deliveries.join(deliveryTimeout);
        survive("The worker", () -> {
            lease.release(owner);
            return true;
        });
    }

    /**
     * Whatever happens, the calling thread goes on: without it nothing would be done, and nobody would notice.
     *
     * @return false also if the step did not end well
     */
    static boolean survive(final String who, final BooleanSupplier step) {
        try {
            return step.getAsBoolean();
        } catch (final CancellationException e) {
            // the container stops, or another one has the lease
            return false;
        } catch (final Throwable e) {
            // the message may hold anything
            LOG.error("{} was interrupted and will go on: {}", who, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Applies the next event, syncs the next grant and looks up the next licenses to take over. Events come first, so
     * that a refund counts before more licenses are created; but only one at a time, so that a steady stream of them
     * does not hold up the rest. What this has changed is then passed on to the deliveries.
     *
     * @return false if there is nothing to do for now
     */
    private boolean step() {
        deliveries.start();
        if (!retried) {
            inbox.retryFailed();
            retried = true;
        }
        final boolean applied = inbox.applyNext();
        waitingChanged |= applied;
        final Instant now = Instant.now();
        housekeeping.run(now);
        final boolean synced = sync.syncNext(now);
        final boolean lookedUp = sync.adoptNext(now);
        waitingChanged |= lookedUp;
        // must not hold up licenses if it fails
        survive("Dispatching changes", () -> {
            outbox.dispatch();
            return true;
        });
        if (applied || synced || lookedUp) {
            return true;
        }
        // a refund often arrives right before its order
        if (waitingChanged && !inbox.hasNew()) {
            ledger.reportWaiting();
            waitingChanged = false;
        }
        return false;
    }

    private void requireLease() {
        if (stopping || !lease.acquire(owner, Instant.now())) {
            throw new CancellationException("the worker has to stop");
        }
    }

    /** Until the next look for something to do, or until there is a permit. */
    static void pause(final Semaphore work) {
        try {
            work.tryAcquire(PAUSE.toMillis(), TimeUnit.MILLISECONDS);
            // once is enough, however many events were saved
            work.drainPermits();
        } catch (final InterruptedException e) {
            // nobody interrupts these threads; if it happens all the same, the pause is over
        }
    }
}
