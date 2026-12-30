package com.taskScheduller.repository;

import java.time.Instant;
import java.util.Objects;

/**
 * A scheduled run that this instance claimed: the execution row already exists with status
 * {@code PENDING}, this instance as owner and a lease.
 */
public record ClaimedRun(String executionId, String workflowId, Instant startTime) {

    public ClaimedRun {
        Objects.requireNonNull(executionId, "executionId must not be null");
        Objects.requireNonNull(workflowId, "workflowId must not be null");
        Objects.requireNonNull(startTime, "startTime must not be null");
    }
}
