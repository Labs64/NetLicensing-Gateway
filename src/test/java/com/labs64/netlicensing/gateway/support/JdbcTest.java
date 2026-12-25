package com.labs64.netlicensing.gateway.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class JdbcTest {

    /** Both databases would round a time to microseconds, and so to one later than it is compared with. */
    @Test
    void aTimeIsCutToWhatTheDatabasesStore() {
        assertThat(Jdbc.utc(Instant.parse("2026-12-25T10:00:00.123456789Z")).toInstant())
                .isEqualTo(Instant.parse("2026-12-25T10:00:00.123456Z"));
    }
}
