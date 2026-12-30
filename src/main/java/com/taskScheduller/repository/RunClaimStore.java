package com.taskScheduller.repository;

import java.time.Duration;
import java.util.List;

/**
 * Hands out due scheduled runs so that each one is claimed by exactly one instance.
 */
public interface RunClaimStore {

    /**
     * Claims at most {@code limit} enabled CRON workflows whose next run time has passed. In the same
     * transaction it moves each workflow's next run time one interval past the database clock and
     * inserts a {@code PENDING} execution owned by {@code ownerId} with a lease of {@code lease}.
     */
    List<ClaimedRun> claimDueRuns(String ownerId, int limit, Duration lease);

    /**
     * Extends the lease of every {@code PENDING} or {@code RUNNING} execution owned by {@code ownerId}.
     *
     * @return how many executions were renewed
     */
    int renewLeases(String ownerId, Duration lease);
}
