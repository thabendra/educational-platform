package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

/** The backoff calculation (PLT-04 unit test): from the poll interval, doubling, up to the cap. */
class BackoffTest {

    private final Backoff backoff = new Backoff(Duration.ofMillis(200), Duration.ofSeconds(5));

    @Test
    void withTheCatalogueDefaultsItDoublesFrom200MsUpTo5s() {
        assertThat(IntStream.rangeClosed(0, 7).mapToObj(backoff::after).map(Duration::toMillis))
                .containsExactly(200L, 400L, 800L, 1_600L, 3_200L, 5_000L, 5_000L, 5_000L);
    }

    @Test
    void manyFailuresStayAtTheCapWithoutOverflowing() {
        assertThat(backoff.after(31)).isEqualTo(Duration.ofSeconds(5));
        assertThat(backoff.after(64)).isEqualTo(Duration.ofSeconds(5));
        assertThat(backoff.after(Integer.MAX_VALUE)).isEqualTo(Duration.ofSeconds(5));
        assertThat(new Backoff(Duration.ofDays(1), Duration.ofDays(3650)).after(40)).isEqualTo(Duration.ofDays(3650));
    }

    @Test
    void aNegativeCountIsTreatedAsTheFirstFailure() {
        assertThat(backoff.after(-1)).isEqualTo(Duration.ofMillis(200));
    }

    @Test
    void theFirstWaitMustBePositiveAndNotAboveTheCap() {
        assertThatThrownBy(() -> new Backoff(Duration.ZERO, Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Backoff(Duration.ofSeconds(6), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
