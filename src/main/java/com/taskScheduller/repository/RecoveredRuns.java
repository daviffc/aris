package com.taskScheduller.repository;

import java.util.List;
import java.util.Objects;

/**
 * Result of one recovery pass over runs whose lease expired.
 *
 * @param reclaimed runs this instance took over and must execute again
 * @param failed    how many runs were marked {@code FAILED} because they had used all their attempts
 */
public record RecoveredRuns(List<ClaimedRun> reclaimed, int failed) {

    public static final RecoveredRuns NONE = new RecoveredRuns(List.of(), 0);

    public RecoveredRuns {
        reclaimed = List.copyOf(Objects.requireNonNull(reclaimed, "reclaimed must not be null"));

        if (failed < 0) {
            throw new IllegalArgumentException("failed must not be negative");
        }
    }
}
