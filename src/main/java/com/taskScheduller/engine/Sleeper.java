package com.taskScheduller.engine;

/**
 * Pauses the current thread. Production code uses {@link ThreadUtils#sleepQuietly(long)}, which keeps
 * the interrupt flag; tests pass a recorder so they can check the delays without waiting for them.
 */
@FunctionalInterface
interface Sleeper {

    void sleep(long millis);
}
