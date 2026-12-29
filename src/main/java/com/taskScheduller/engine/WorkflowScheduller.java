
package com.taskScheduller.engine;

import com.taskScheduller.domain.Execution;
import com.taskScheduller.domain.Workflow;
import com.taskScheduller.domain.enums.ExecutionStatus;
import com.taskScheduller.domain.enums.TriggerType;
import com.taskScheduller.repository.ExecutionRepository;
import com.taskScheduller.repository.WorkflowRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.PriorityBlockingQueue;

@Component
public class WorkflowScheduller {

    private static final Logger log = LoggerFactory.getLogger(WorkflowScheduller.class);

    private final PriorityBlockingQueue<Workflow> queue;
    private final WorkflowExecutor executor;
    private final ExecutionRepository executionRepository;
    private final WorkflowRepository workflowRepository;

    private volatile boolean running = false;
    private Thread worker;

    @Autowired
    public WorkflowScheduller(
            WorkflowExecutor executor,
            ExecutionRepository executionRepository,
            WorkflowRepository workflowRepository
    ) {
        this.queue = new PriorityBlockingQueue<>(
                11,
                (a, b) -> a.getTrigger().getNextRunTime()
                        .compareTo(b.getTrigger().getNextRunTime())
        );

        this.executor = executor;
        this.executionRepository = executionRepository;
        this.workflowRepository = workflowRepository;
    }

    public WorkflowScheduller(
            WorkflowExecutor executor,
            ExecutionRepository executionRepository
    ) {
        this(executor, executionRepository, null);
    }

    public void schedule(Workflow workflow) {
        if (workflow.getTrigger().getType() != TriggerType.CRON) {
            throw new IllegalArgumentException(
                    "Trigger type must be CRON"
            );
        }

        if (!workflow.isEnabled()) {
            return;
        }

        queue.add(workflow);
    }

    public Workflow peekNext() {
        return queue.peek();
    }

    public Workflow pollNext() {
        return queue.poll();
    }

    public boolean isEmpty() {
        return queue.isEmpty();
    }

    public int size() {
        return queue.size();
    }

    public synchronized void start() {
        if (running) {
            return;
        }

        running = true;

        worker = new Thread(
                this::runLoop,
                "aris-workflow-scheduler"
        );

        worker.start();
    }

    @PreDestroy
    public void stop() {
        Thread currentWorker;

        synchronized (this) {
            if (!running) {
                return;
            }

            log.info("Scheduler stopping");

            running = false;
            currentWorker = worker;

            if (currentWorker != null) {
                currentWorker.interrupt();
            }
        }

        if (currentWorker != null
                && currentWorker != Thread.currentThread()) {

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

    private void runLoop() {
        while (running) {
            Workflow next = peekNext();

            if (next == null) {
                ThreadUtils.sleepQuietly(500);
                continue;
            }

            long millisUntilDue = Duration.between(
                    Instant.now(),
                    next.getTrigger().getNextRunTime()
            ).toMillis();

            if (millisUntilDue > 0) {
                ThreadUtils.sleepQuietly(
                        Math.min(millisUntilDue, 500)
                );
                continue;
            }

            Workflow due = pollNext();

            if (due == null) {
                continue;
            }

            try {
                runOnce(due);
            } finally {
                if (running) {
                    reschedule(due);
                }
            }
        }
    }

    private void runOnce(Workflow due) {
        Execution execution = new Execution(due.getId());

        MDC.put(ExecutionMdc.WORKFLOW_ID, due.getId());
        MDC.put(ExecutionMdc.EXECUTION_ID, execution.getId());

        try {
            executionRepository.save(execution);

            execution.markRunning();
            executionRepository.save(execution);

            executor.execute(due, execution);

            executionRepository.save(execution);

            log.info(
                    "Scheduled execution {} of workflow {} finished with status {}",
                    execution.getId(), due.getId(), execution.getStatus()
            );

        } catch (Exception e) {
            if (execution.getStatus() == ExecutionStatus.PENDING
                    || execution.getStatus() == ExecutionStatus.RUNNING) {
                execution.markFailed();
            }

            if (running) {
                log.error(
                        "Scheduled execution {} of workflow {} crashed",
                        execution.getId(), due.getId(), e
                );
            }

            try {
                executionRepository.save(execution);

            } catch (Exception persistenceError) {
                log.error(
                        "Failed to persist execution {} of workflow {}",
                        execution.getId(), due.getId(), persistenceError
                );
            }

        } finally {
            MDC.remove(ExecutionMdc.EXECUTION_ID);
            MDC.remove(ExecutionMdc.WORKFLOW_ID);
        }
    }

    /**
     * Computes the next run and puts the workflow back in the queue.
     *
     * <p>Persisting the next run time is best effort: if the database is down, the
     * workflow stays scheduled in memory and the new time is written on a later run.
     * Before this, a failed save skipped the re-queue and the workflow silently
     * stopped running until the application restarted.
     */
    private void reschedule(Workflow due) {
        try {
            due.getTrigger().advanceNextRunTime();
        } catch (RuntimeException e) {
            log.error("Cannot compute the next run of workflow {}; it is no longer scheduled",
                    due.getId(), e);
            return;
        }

        if (workflowRepository != null) {
            try {
                workflowRepository.save(due);
            } catch (Exception e) {
                log.error(
                        "Failed to persist next run {} of workflow {}; keeping it scheduled in memory",
                        due.getTrigger().getNextRunTime(), due.getId(), e
                );
            }
        }

        if (running && due.isEnabled()) {
            queue.add(due);
        }
    }
}
