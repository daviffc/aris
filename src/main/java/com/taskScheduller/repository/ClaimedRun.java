package com.taskScheduller.repository;

import java.time.Instant;
import java.util.Objects;

/**
 * A scheduled run that this instance claimed: the execution row already exists with status
 * {@code PENDING}, this instance as owner and a lease.
 *
 * @param attempt how many times the run was claimed: 1 for a fresh claim, more when the run was taken
 *                back after the lease of a previous owner expired. Together with the owner it fences
 *                the writes of the run (see {@link RunClaimStore#startRun}).
 */
public record ClaimedRun(String executionId, String workflowId, Instant startTime, int attempt) {

    public ClaimedRun {
        Objects.requireNonNull(executionId, "executionId must not be null");
        Objects.requireNonNull(workflowId, "workflowId must not be null");
        Objects.requireNonNull(startTime, "startTime must not be null");

        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be at least 1");
        }
    }

    /** A first claim of a due run. */
    public ClaimedRun(String executionId, String workflowId, Instant startTime) {
        this(executionId, workflowId, startTime, 1);
    }
}
