package com.taskScheduller.engine;

import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;

/**
 * Delay before a failed step is tried again.
 *
 * <p>The delay doubles on every retry, starting from the step's {@code retryBackoffMillis}, and is
 * capped by {@code maxDelayMillis}. It uses "equal jitter": half of the exponential delay is fixed and
 * the other half is random. The fixed half keeps a minimum pause, so a receiver that is down is not hit
 * again right away; the random half spreads the retries of many runs that failed at the same moment,
 * so they do not all come back at the same instant.
 *
 * <p>Example with a base of 1000 ms: the first retry waits 500 to 1000 ms, the second 1000 to 2000 ms,
 * the third 2000 to 4000 ms, and so on until the cap.
 */
public final class RetryBackoff {

    /** Default cap of a single retry delay: five minutes. */
    public static final long DEFAULT_MAX_DELAY_MILLIS = 300_000;

    private static final RandomGenerator THREAD_LOCAL_RANDOM =
            () -> ThreadLocalRandom.current().nextLong();

    private final long maxDelayMillis;
    private final RandomGenerator random;

    public RetryBackoff(long maxDelayMillis, RandomGenerator random) {
        if (maxDelayMillis <= 0) {
            throw new IllegalArgumentException("maxDelayMillis must be positive");
        }

        this.maxDelayMillis = maxDelayMillis;
        this.random = Objects.requireNonNull(random, "random must not be null");
    }

    public static RetryBackoff withMaxDelay(long maxDelayMillis) {
        return new RetryBackoff(maxDelayMillis, THREAD_LOCAL_RANDOM);
    }

    /**
     * @param baseMillis  the step's {@code retryBackoffMillis}; 0 disables the pause
     * @param retryNumber 1 for the first retry (the second attempt), 2 for the next one, and so on
     * @return how long to wait before the retry, between half of the exponential delay and all of it
     */
    public long delayMillis(long baseMillis, int retryNumber) {
        if (baseMillis < 0) {
            throw new IllegalArgumentException("baseMillis must be >= 0");
        }

        if (retryNumber < 1) {
            throw new IllegalArgumentException("retryNumber must be >= 1");
        }

        if (baseMillis == 0) {
            return 0;
        }

        // A base above the cap is honoured: the user asked for at least that long.
        long ceiling = Math.max(maxDelayMillis, baseMillis);
        long exponential = exponential(baseMillis, retryNumber - 1, ceiling);
        long fixed = exponential / 2;

        return fixed + random.nextLong(exponential - fixed + 1);
    }

    public long getMaxDelayMillis() {
        return maxDelayMillis;
    }

    /** {@code base * 2^doublings}, never above {@code ceiling} and without overflowing. */
    private static long exponential(long base, int doublings, long ceiling) {
        long value = base;

        for (int i = 0; i < doublings && value < ceiling; i++) {
            value = value > ceiling / 2 ? ceiling : value * 2;
        }

        return Math.min(value, ceiling);
    }
}
