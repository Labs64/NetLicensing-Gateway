package com.labs64.netlicensing.gateway.worker;

import static com.labs64.netlicensing.gateway.support.Jdbc.utc;

import java.time.Duration;
import java.time.Instant;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.support.Jdbc;

/** Lets one container at a time do the work. Runs out by itself, in case its owner is gone. */
@Component
public class Lease {

    private static final Duration SHORTEST = Duration.ofSeconds(60);
    private static final String NAME = "worker";

    private final JdbcClient jdbc;
    private final Duration length;

    /** @param timeout how long a call to NetLicensing can take; the lease is renewed before each */
    public Lease(final DataSource dataSource, @Value("${gateway.netlicensing.timeout}") final Duration timeout) {
        this.jdbc = Jdbc.client(dataSource);
        final Duration twoCalls = timeout.multipliedBy(2);
        this.length = twoCalls.compareTo(SHORTEST) > 0 ? twoCalls : SHORTEST;
    }

    /**
     * Takes the lease if it is free, or renews it.
     *
     * @return false if another owner has it
     */
    public boolean acquire(final String owner, final Instant now) {
        return jdbc.sql("UPDATE lease SET owner = ?, expires_at = ? WHERE name = ? AND (owner = ? OR expires_at <= ?)")
                .params(owner, utc(now.plus(length)), NAME, owner, utc(now)).update() == 1
                || jdbc.sql("INSERT INTO lease (name, owner, expires_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                        .params(NAME, owner, utc(now.plus(length))).update() == 1;
    }

    /**
     * Whether the owner has the lease and keeps it for longer than the given time. Does not renew it: threads beside
     * the worker would keep it alive when the worker itself hangs.
     */
    public boolean holds(final String owner, final Instant now, final Duration left) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM lease WHERE name = ? AND owner = ? AND expires_at > ?)")
                .params(NAME, owner, utc(now.plus(left))).query(Boolean.class).single();
    }

    /** Longer than a call to NetLicensing can take. */
    Duration length() {
        return length;
    }

    /** Does nothing if another owner has it. */
    public void release(final String owner) {
        jdbc.sql("DELETE FROM lease WHERE name = ? AND owner = ?").params(NAME, owner).update();
    }
}
