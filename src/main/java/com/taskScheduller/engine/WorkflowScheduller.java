package com.taskScheduller.engine;

import com.taskScheduller.config.SchedulerProperties;
import com.taskScheduller.domain.Execution;
import com.taskScheduller.domain.ExecutionLog;
import com.taskScheduller.domain.Workflow;
import com.taskScheduller.domain.enums.ExecutionStatus;
import com.taskScheduller.domain.enums.StepStatus;
import com.taskScheduller.repository.ClaimedRun;
import com.taskScheduller.repository.ExecutionRepository;
import com.taskScheduller.repository.RecoveredRuns;
import com.taskScheduller.repository.RunClaimStore;
import com.taskScheduller.repository.WorkflowRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

/**
 * Polls PostgreSQL for due scheduled runs and hands each one to the execution pool.
 *
 * <p>There is no in-memory queue: the {@code workflows.next_run_time} column is the schedule, and
 * {@link RunClaimStore} guarantees that one due slot is claimed by one instance. The polling thread
 * only claims, dispatches and renews leases; the workflow steps run on the execution pool, so a slow
 * workflow does not delay the others. A semaphore caps how many claimed runs this instance holds, so it
 * never claims more work than it can start.
 *
 * <p>Recovery: before claiming new due runs, every poll takes back runs whose owner stopped renewing
 * the lease (the instance crashed, was killed or lost the database). Such a run is executed again from
 * its first step, up to {@code max-run-attempts} claims in total, and then marked {@code FAILED}. The
 * semantics are at-least-once: a step can run twice, which is why HTTP actions send an idempotency key.
 * Every write about a run goes through {@link RunClaimStore#startRun} and
 * {@link RunClaimStore#completeRun}, which refuse it once the claim was lost.
 */
@Component
public class WorkflowScheduller {

    private static final Logger log = LoggerFactory.getLogger(WorkflowScheduller.class);

    private final RunClaimStore claims;
    private final WorkflowRepository workflowRepository;
    private final ExecutionRepository executionRepository;
    private final WorkflowExecutor executor;
    private final ExecutorService executionPool;
    private final SchedulerProperties properties;
    private final Semaphore freeSlots;

    private volatile boolean running = false;
    private Thread worker;

    public WorkflowScheduller(
            RunClaimStore claims,
            WorkflowRepository workflowRepository,
            ExecutionRepository executionRepository,
            WorkflowExecutor executor,
            ExecutorService executionPool,
            SchedulerProperties properties
    ) {
        this.claims = claims;
        this.workflowRepository = workflowRepository;
        this.executionRepository = executionRepository;
        this.executor = executor;
        this.executionPool = executionPool;
        this.properties = properties;
        this.freeSlots = new Semaphore(properties.maxConcurrentRuns());
    }

    public String instanceId() {
        return properties.instanceId();
    }

    /** Scheduled runs this instance can still start right now. */
    public int freeSlots() {
        return freeSlots.availablePermits();
    }

    public synchronized void start() {
        if (running) {
            return;
        }

        running = true;

        worker = new Thread(this::pollLoop, "aris-workflow-scheduler");
        worker.start();
    }

    @PreDestroy
    public void stop() {
        Thread currentWorker;

        synchronized (this) {
            if (!running) {
                return;
            }

            log.info("Scheduler {} stopping", properties.instanceId());

            running = false;
            currentWorker = worker;

            if (currentWorker != null) {
                currentWorker.interrupt();
            }
        }

        if (currentWorker != null && currentWorker != Thread.currentThread()) {
            try {
                currentWorker.join(30000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            if (currentWorker.isAlive()) {
                log.warn("Scheduler worker did not stop within 30 seconds");
            }
        }
    }

    private void pollLoop() {
        long nextHeartbeat = 0;

        while (running) {
            long now = System.currentTimeMillis();

            if (now >= nextHeartbeat) {
                renewLeases();
                nextHeartbeat = now + properties.heartbeatInterval().toMillis();
            }

            pollOnce();

            ThreadUtils.sleepQuietly(properties.pollInterval().toMillis());
        }
    }

    private void renewLeases() {
        try {
            claims.renewLeases(properties.instanceId(), properties.lease());
        } catch (Exception e) {
            if (running) {
                log.error("Failed to renew the leases of instance {}; retrying on the next heartbeat",
                        properties.instanceId(), e);
            }
        }
    }

    /**
     * Takes back expired runs first, then claims as many due runs as there are free slots left, and
     * dispatches them. A database error is logged and the next poll tries again: nothing was claimed,
     * because each claim is one transaction.
     */
    private void pollOnce() {
        int slots = freeSlots.availablePermits();

        if (slots == 0 || !freeSlots.tryAcquire(slots)) {
            return;
        }

        List<ClaimedRun> claimed = new ArrayList<>();

        try {
            claimed.addAll(recoverExpired(slots));

            if (claimed.size() < slots) {
                claimed.addAll(claims.claimDueRuns(
                        properties.instanceId(), slots - claimed.size(), properties.lease()));
            }
        } catch (Exception e) {
            if (running) {
                log.error("Failed to claim due runs; retrying in {}", properties.pollInterval(), e);
            }
        } finally {
            freeSlots.release(slots - claimed.size());
        }

        for (ClaimedRun run : claimed) {
            dispatch(run);
        }
    }

    private List<ClaimedRun> recoverExpired(int slots) {
        RecoveredRuns recovered = claims.recoverExpiredRuns(
                properties.instanceId(), slots, properties.lease(), properties.maxRunAttempts());

        if (recovered.failed() > 0) {
            log.warn("Marked {} scheduled runs as FAILED: their lease expired after {} attempts",
                    recovered.failed(), properties.maxRunAttempts());
        }

        for (ClaimedRun run : recovered.reclaimed()) {
            log.warn("Took over scheduled execution {} of workflow {} after its lease expired (attempt {} of {})",
                    run.executionId(), run.workflowId(), run.attempt(), properties.maxRunAttempts());
        }

        return recovered.reclaimed();
    }

    private void dispatch(ClaimedRun run) {
        try {
            executionPool.execute(() -> {
                try {
                    runClaimed(run);
                } finally {
                    freeSlots.release();
                }
            });
        } catch (RejectedExecutionException e) {
            freeSlots.release();

            log.error("Execution pool rejected scheduled execution {} of workflow {}",
                    run.executionId(), run.workflowId(), e);

            Execution execution = toExecution(run);
            execution.markFailed();
            completeQuietly(run, execution);
        }
    }

    private void runClaimed(ClaimedRun run) {
        MDC.put(ExecutionMdc.WORKFLOW_ID, run.workflowId());
        MDC.put(ExecutionMdc.EXECUTION_ID, run.executionId());

        Execution execution = toExecution(run);

        try {
            execution = prepare(run);

            Optional<Workflow> workflow = workflowRepository.findById(run.workflowId());

            if (workflow.isEmpty()) {
                log.error("Workflow {} of scheduled execution {} no longer exists",
                        run.workflowId(), run.executionId());
                execution.markFailed();
                completeQuietly(run, execution);
                return;
            }

            if (!claims.startRun(run, properties.instanceId())) {
                log.warn("Scheduled execution {} of workflow {} was taken over before it started; skipping it",
                        run.executionId(), run.workflowId());
                return;
            }

            execution.markRunning();

            executor.execute(workflow.get(), execution);

            if (claims.completeRun(run, properties.instanceId(), execution)) {
                log.info("Scheduled execution {} of workflow {} finished with status {}",
                        execution.getId(), run.workflowId(), execution.getStatus());
            } else {
                logLostClaim(run, execution);
            }

        } catch (Exception e) {
            if (execution.getStatus() == ExecutionStatus.PENDING
                    || execution.getStatus() == ExecutionStatus.RUNNING) {
                execution.markFailed();
            }

            log.error("Scheduled execution {} of workflow {} crashed",
                    execution.getId(), run.workflowId(), e);

            completeQuietly(run, execution);

        } finally {
            MDC.remove(ExecutionMdc.EXECUTION_ID);
            MDC.remove(ExecutionMdc.WORKFLOW_ID);
        }
    }

    /**
     * The in-memory execution for a claimed run. A run taken over after a lease expired keeps the logs
     * of its earlier attempts and gets one more line saying that it starts again from the first step.
     */
    private Execution prepare(ClaimedRun run) {
        if (run.attempt() == 1) {
            return toExecution(run);
        }

        List<ExecutionLog> logs = new ArrayList<>(executionRepository.findById(run.executionId())
                .map(Execution::getLogs)
                .orElse(List.of()));

        logs.add(new ExecutionLog(
                ExecutionLog.RECOVERY_STEP_ID,
                ExecutionLog.RECOVERY_STEP_NAME,
                StepStatus.RETRYING,
                "Lease of the previous owner expired; running again from the first step on " + properties.instanceId(),
                run.attempt()
        ));

        return Execution.restore(
                run.executionId(),
                run.workflowId(),
                ExecutionStatus.PENDING,
                run.startTime(),
                null,
                logs
        );
    }

    private static Execution toExecution(ClaimedRun run) {
        return Execution.restore(
                run.executionId(),
                run.workflowId(),
                ExecutionStatus.PENDING,
                run.startTime(),
                null,
                List.of()
        );
    }

    private void completeQuietly(ClaimedRun run, Execution execution) {
        try {
            if (!claims.completeRun(run, properties.instanceId(), execution)) {
                logLostClaim(run, execution);
            }
        } catch (Exception e) {
            log.error("Failed to persist execution {} of workflow {}",
                    execution.getId(), execution.getWorkflowId(), e);
        }
    }

    private void logLostClaim(ClaimedRun run, Execution execution) {
        log.warn("Lost the lease of scheduled execution {} of workflow {} (attempt {}); "
                        + "another instance took it over, so the result {} was discarded",
                run.executionId(), run.workflowId(), run.attempt(), execution.getStatus());
    }
}
