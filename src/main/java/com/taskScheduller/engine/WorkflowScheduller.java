package com.taskScheduller.engine;

import com.taskScheduller.config.SchedulerProperties;
import com.taskScheduller.domain.Execution;
import com.taskScheduller.domain.Workflow;
import com.taskScheduller.domain.enums.ExecutionStatus;
import com.taskScheduller.repository.ClaimedRun;
import com.taskScheduller.repository.ExecutionRepository;
import com.taskScheduller.repository.RunClaimStore;
import com.taskScheduller.repository.WorkflowRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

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
     * Claims as many due runs as there are free slots and dispatches them. A database error is logged
     * and the next poll tries again: nothing was claimed, because the claim is one transaction.
     */
    private void pollOnce() {
        int slots = freeSlots.availablePermits();

        if (slots == 0 || !freeSlots.tryAcquire(slots)) {
            return;
        }

        List<ClaimedRun> claimed = List.of();

        try {
            claimed = claims.claimDueRuns(properties.instanceId(), slots, properties.lease());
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
            saveQuietly(execution);
        }
    }

    private void runClaimed(ClaimedRun run) {
        Execution execution = toExecution(run);

        MDC.put(ExecutionMdc.WORKFLOW_ID, run.workflowId());
        MDC.put(ExecutionMdc.EXECUTION_ID, run.executionId());

        try {
            Optional<Workflow> workflow = workflowRepository.findById(run.workflowId());

            if (workflow.isEmpty()) {
                log.error("Workflow {} of scheduled execution {} no longer exists",
                        run.workflowId(), run.executionId());
                execution.markFailed();
                saveQuietly(execution);
                return;
            }

            execution.markRunning();
            executionRepository.save(execution);

            executor.execute(workflow.get(), execution);

            executionRepository.save(execution);

            log.info("Scheduled execution {} of workflow {} finished with status {}",
                    execution.getId(), run.workflowId(), execution.getStatus());

        } catch (Exception e) {
            if (execution.getStatus() == ExecutionStatus.PENDING
                    || execution.getStatus() == ExecutionStatus.RUNNING) {
                execution.markFailed();
            }

            log.error("Scheduled execution {} of workflow {} crashed",
                    execution.getId(), run.workflowId(), e);

            saveQuietly(execution);

        } finally {
            MDC.remove(ExecutionMdc.EXECUTION_ID);
            MDC.remove(ExecutionMdc.WORKFLOW_ID);
        }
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

    private void saveQuietly(Execution execution) {
        try {
            executionRepository.save(execution);
        } catch (Exception e) {
            log.error("Failed to persist execution {} of workflow {}",
                    execution.getId(), execution.getWorkflowId(), e);
        }
    }
}
