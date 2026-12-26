package com.labs64.netlicensing.gateway.worker;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.labs64.netlicensing.gateway.out.Outbox;

/** Serves each target on a thread of its own, so that a slow or broken one delays nobody else. */
final class Deliveries {

    private static final Logger LOG = LoggerFactory.getLogger(Deliveries.class);

    private record Server(Thread thread, Semaphore work) {
    }

    private final Outbox outbox;
    private final BooleanSupplier holdsLease;
    private final BooleanSupplier stopping;
    private volatile List<Server> servers = List.of();

    /** @param holdsLease whether the lease lasts for another delivery; asked before each */
    Deliveries(final Outbox outbox, final BooleanSupplier holdsLease, final BooleanSupplier stopping) {
        this.outbox = outbox;
        this.holdsLease = holdsLease;
        this.stopping = stopping;
    }

    /** Does nothing if the threads are there already. Like {@link #join}, only for the thread of the worker. */
    void start() {
        if (!servers.isEmpty()) {
            return;
        }
        final List<Server> started = new ArrayList<>();
        for (final String target : outbox.targets()) {
            final Semaphore work = new Semaphore(0);
            started.add(new Server(Thread.ofVirtual().name("target " + target).start(() -> serve(target, work)),
                    work));
        }
        servers = started;
    }

    /** Ends every pause. */
    void wake() {
        servers.forEach(server -> server.work().release());
    }

    /** Waits for the threads, which end by themselves when the worker stops. */
    void join(final Duration longest) {
        wake();
        final Instant end = Instant.now().plus(longest);
        try {
            for (final Server server : servers) {
                if (!server.thread().join(Duration.between(Instant.now(), end))) {
                    LOG.warn("The delivery to a {} is still running; it is done again after the next start.",
                            server.thread().getName());
                }
            }
        } catch (final InterruptedException e) {
            // nobody interrupts the worker; if it happens all the same, it does not wait
        }
        servers = List.of();
    }

    private void serve(final String target, final Semaphore work) {
        while (!stopping.getAsBoolean()) {
            if (!Worker.survive("Target " + target,
                    () -> holdsLease.getAsBoolean() && outbox.deliverNext(target, Instant.now()))) {
                Worker.pause(work);
            }
        }
    }
}
