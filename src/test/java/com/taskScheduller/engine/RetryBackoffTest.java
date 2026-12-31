package com.taskScheduller.engine;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryBackoffTest {

    /** Always draws the smallest value, so the delay is the fixed half only. */
    private static final RandomGenerator LOWEST = new RandomGenerator() {
        @Override
        public long nextLong() {
            return 0;
        }

        @Override
        public long nextLong(long bound) {
            return 0;
        }
    };

    /** Always draws the largest value, so the delay is the whole exponential delay. */
    private static final RandomGenerator HIGHEST = new RandomGenerator() {
        @Override
        public long nextLong() {
            return Long.MAX_VALUE;
        }

        @Override
        public long nextLong(long bound) {
            return bound - 1;
        }
    };

    @Test
    void delayDoublesOnEveryRetry_betweenHalfAndAllOfTheExponentialDelay() {
        RetryBackoff lowest = new RetryBackoff(60_000, LOWEST);
        RetryBackoff highest = new RetryBackoff(60_000, HIGHEST);

        assertThat(lowest.delayMillis(1_000, 1)).isEqualTo(500);
        assertThat(lowest.delayMillis(1_000, 2)).isEqualTo(1_000);
        assertThat(lowest.delayMillis(1_000, 3)).isEqualTo(2_000);
        assertThat(lowest.delayMillis(1_000, 4)).isEqualTo(4_000);

        assertThat(highest.delayMillis(1_000, 1)).isEqualTo(1_000);
        assertThat(highest.delayMillis(1_000, 2)).isEqualTo(2_000);
        assertThat(highest.delayMillis(1_000, 3)).isEqualTo(4_000);
        assertThat(highest.delayMillis(1_000, 4)).isEqualTo(8_000);
    }

    @Test
    void delayStopsGrowingAtTheCap() {
        assertThat(new RetryBackoff(5_000, HIGHEST).delayMillis(1_000, 10)).isEqualTo(5_000);
        assertThat(new RetryBackoff(5_000, LOWEST).delayMillis(1_000, 10)).isEqualTo(2_500);
    }

    @Test
    void baseAboveTheCap_isHonoured() {
        assertThat(new RetryBackoff(500, HIGHEST).delayMillis(1_000, 3)).isEqualTo(1_000);
        assertThat(new RetryBackoff(500, LOWEST).delayMillis(1_000, 3)).isEqualTo(500);
    }

    @Test
    void zeroBase_meansNoPause() {
        assertThat(new RetryBackoff(60_000, HIGHEST).delayMillis(0, 1)).isZero();
        assertThat(new RetryBackoff(60_000, HIGHEST).delayMillis(0, 50)).isZero();
    }

    @Test
    void manyRetries_doNotOverflow() {
        RetryBackoff backoff = new RetryBackoff(Long.MAX_VALUE, HIGHEST);

        assertThat(backoff.delayMillis(Long.MAX_VALUE / 3, Integer.MAX_VALUE))
                .isPositive()
                .isEqualTo(Long.MAX_VALUE);
        assertThat(new RetryBackoff(60_000, HIGHEST).delayMillis(1, Integer.MAX_VALUE))
                .isEqualTo(60_000);
    }

    @Test
    void realRandom_staysInRange_andSpreadsTheDelays() {
        RetryBackoff backoff = RetryBackoff.withMaxDelay(60_000);
        Set<Long> distinct = new HashSet<>();

        for (int i = 0; i < 1_000; i++) {
            long delay = backoff.delayMillis(1_000, 3);
            assertThat(delay).isBetween(2_000L, 4_000L);
            distinct.add(delay);
        }

        // 1000 draws over 2001 possible values: identical delays would mean there is no jitter.
        assertThat(distinct).hasSizeGreaterThan(100);
    }

    @Test
    void invalidArguments_areRejected() {
        assertThatThrownBy(() -> new RetryBackoff(0, LOWEST))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryBackoff(1_000, null))
                .isInstanceOf(NullPointerException.class);

        RetryBackoff backoff = new RetryBackoff(1_000, LOWEST);

        assertThatThrownBy(() -> backoff.delayMillis(-1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> backoff.delayMillis(100, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
