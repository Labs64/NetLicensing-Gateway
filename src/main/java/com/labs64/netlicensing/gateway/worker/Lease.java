package com.labs64.netlicensing.gateway.worker;

import static com.labs64.netlicensing.gateway.support.Jdbc.utc;

import java.time.Duration;
import java.time.Instant;

import javax.sql.DataSource;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.support.Jdbc;

/** Lets one container at a time do the work. Runs out by itself, in case its owner is gone. */
@Component
public class Lease {

    /** Twice as long as a call to NetLicensing can take, as it is renewed before each. */
    private static final Duration LENGTH = Duration.ofSeconds(60);
    private static final String NAME = "worker";

    private final JdbcClient jdbc;

    public Lease(final DataSource dataSource) {
        this.jdbc = Jdbc.client(dataSource);
    }

    /**
     * Takes the lease if it is free, or renews it.
     *
     * @return false if another owner has it
     */
    public boolean acquire(final String owner, final Instant now) {
        return jdbc.sql("UPDATE lease SET owner = ?, expires_at = ? WHERE name = ? AND (owner = ? OR expires_at <= ?)")
                .params(owner, utc(now.plus(LENGTH)), NAME, owner, utc(now)).update() == 1
                || jdbc.sql("INSERT INTO lease (name, owner, expires_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                        .params(NAME, owner, utc(now.plus(LENGTH))).update() == 1;
    }

    /** Does nothing if another owner has it. */
    public void release(final String owner) {
        jdbc.sql("DELETE FROM lease WHERE name = ? AND owner = ?").params(NAME, owner).update();
    }
}
