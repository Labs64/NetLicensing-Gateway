package com.labs64.netlicensing.gateway.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BackoffTest {

    @ParameterizedTest
    @CsvSource({"1, 1", "2, 2", "3, 4", "4, 8", "5, 16", "6, 32", "7, 60", "8, 60", "1000000, 60"})
    void theDelayDoublesUpToAnHour(final int attempts, final int minutes) {
        assertThat(Backoff.delay(attempts)).isEqualTo(Duration.ofMinutes(minutes));
    }
}
