package com.taskScheduller.repository;

import com.taskScheduller.domain.Execution;

import java.time.Duration;
import java.util.List;

/**
 * Hands out due scheduled runs so that each one is claimed by exactly one instance, and takes back
 * the runs of instances that stopped renewing their leases.
 *
 * <p>Semantics are at-least-once: a run whose owner disappears is executed again from its first step
 * by another instance. Every write about a claimed run is fenced by the owner and the attempt number,
 * so only the current owner can record its result.
 */
public interface RunClaimStore {

    /**
     * Claims at most {@code limit} enabled CRON workflows whose next run time has passed. In the same
     * transaction it moves each workflow's next run time to its next slot after the database clock
     * (one interval later, or the next time its cron expression matches) and
     * inserts a {@code PENDING} execution owned by {@code ownerId} with a lease of {@code lease}.
     */
    List<ClaimedRun> claimDueRuns(String ownerId, int limit, Duration lease);

    /**
     * Extends the lease of every {@code PENDING} or {@code RUNNING} execution owned by {@code ownerId}.
     *
     * @return how many executions were renewed
     */
    int renewLeases(String ownerId, Duration lease);

    /**
     * Looks at {@code PENDING} or {@code RUNNING} scheduled runs whose lease expired. A run that was
     * claimed fewer than {@code maxAttempts} times is taken over by {@code ownerId}: it goes back to
     * {@code PENDING} with a new lease and its attempt number goes up by one. A run that already used
     * {@code maxAttempts} is marked {@code FAILED} and released. At most {@code limit} runs are taken
     * over in one call; failing exhausted runs does not count against the limit.
     */
    RecoveredRuns recoverExpiredRuns(String ownerId, int limit, Duration lease, int maxAttempts);

    /**
     * Moves a claimed run to {@code RUNNING}, but only while {@code run.attempt()} by {@code ownerId}
     * is still the current claim.
     *
     * @return {@code false} when the claim was lost (the lease expired and the run was taken over or
     * failed); the caller must not execute the run
     */
    boolean startRun(ClaimedRun run, String ownerId);

    /**
     * Records the final state and the step logs of a claimed run and releases its lease, but only
     * while {@code run.attempt()} by {@code ownerId} is still the current claim.
     *
     * @return {@code false} when the claim was lost; nothing was written
     */
    boolean completeRun(ClaimedRun run, String ownerId, Execution execution);
}
