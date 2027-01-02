
package com.taskscheduler.service;

import com.taskscheduler.api.CreateWorkflowRequest;
import com.taskscheduler.api.StepRequest;
import com.taskscheduler.domain.Execution;
import com.taskscheduler.domain.Step;
import com.taskscheduler.domain.Trigger;
import com.taskscheduler.domain.Workflow;
import com.taskscheduler.engine.ExecutionMdc;
import com.taskscheduler.engine.WorkflowExecutor;
import com.taskscheduler.repository.ExecutionRepository;
import com.taskscheduler.repository.WorkflowRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

@Service
public class WorkflowService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowService.class);

    /** Zone used for a cron expression when the request does not name one. */
    static final String DEFAULT_CRON_ZONE = "UTC";

    private final WorkflowRepository workflowRepository;
    private final ExecutionRepository executionRepository;
    private final WorkflowExecutor executor;
    private final ExecutorService executionPool;

    public WorkflowService(
            WorkflowRepository workflowRepository,
            ExecutionRepository executionRepository,
            WorkflowExecutor executor,
            ExecutorService executionPool
    ) {
        this.workflowRepository = workflowRepository;
        this.executionRepository = executionRepository;
        this.executor = executor;
        this.executionPool = executionPool;
    }

    public Workflow create(CreateWorkflowRequest request) {
        Trigger trigger = switch (request.triggerType()) {
            case CRON -> {
                boolean hasInterval = request.intervalSeconds() != null;
                boolean hasExpression = request.cronExpression() != null;

                if (hasInterval == hasExpression) {
                    throw new IllegalArgumentException(
                            "CRON triggers need exactly one of intervalSeconds or cronExpression"
                    );
                }

                if (hasInterval) {
                    yield Trigger.cron(request.intervalSeconds());
                }

                String zone = request.cronZone() == null ? DEFAULT_CRON_ZONE : request.cronZone();
                yield Trigger.cronExpression(request.cronExpression(), zone, Instant.now());
            }

            case MANUAL -> Trigger.manual();

            case WEBHOOK -> throw new IllegalArgumentException(
                    "WEBHOOK triggers are not supported yet"
            );
        };

        String description = request.description() == null
                ? ""
                : request.description();

        Workflow workflow = new Workflow(
                request.name(),
                description,
                trigger
        );

        int order = 1;

        for (StepRequest step : request.steps()) {
            workflow.addStep(new Step(
                    step.name(),
                    order++,
                    step.actionType(),
                    step.config() == null
                            ? Map.of()
                            : step.config(),
                    step.maxRetries() == null
                            ? 0
                            : step.maxRetries(),
                    step.retryBackoffMillis() == null
                            ? 1000
                            : step.retryBackoffMillis()
            ));
        }

        // A CRON workflow is scheduled by its next_run_time column: any instance's
        // WorkflowScheduler claims it from the database once it is due.
        workflowRepository.save(workflow);

        return workflow;
    }

    public Optional<Execution> trigger(String workflowId) {
        return workflowRepository.findById(workflowId).map(workflow -> {
            Execution execution = new Execution(workflow.getId());

            executionRepository.save(execution);

            try {
                executionPool.submit(() -> {
                    MDC.put(ExecutionMdc.WORKFLOW_ID, workflow.getId());
                    MDC.put(ExecutionMdc.EXECUTION_ID, execution.getId());

                    log.info(
                            "Running manual execution {} of workflow {}",
                            execution.getId(), workflow.getId()
                    );

                    try {
                        execution.markRunning();
                        executionRepository.save(execution);

                        executor.execute(workflow, execution);

                    } catch (Exception e) {
                        execution.markFailed();

                        log.error(
                                "Manual execution {} of workflow {} crashed",
                                execution.getId(), workflow.getId(), e
                        );

                    } finally {
                        try {
                            executionRepository.save(execution);
                        } catch (Exception e) {
                            log.error(
                                    "Failed to persist execution {} of workflow {}",
                                    execution.getId(), workflow.getId(), e
                            );
                        } finally {
                            MDC.remove(ExecutionMdc.EXECUTION_ID);
                            MDC.remove(ExecutionMdc.WORKFLOW_ID);
                        }
                    }
                });
            } catch (RejectedExecutionException e) {
                execution.markFailed();
                executionRepository.save(execution);

                throw new RejectedExecutionException(
                        "Execution capacity reached",
                        e
                );
            }

            return execution;
        });
    }
}
