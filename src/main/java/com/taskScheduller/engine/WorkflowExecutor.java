
package com.taskScheduller.engine;

import com.taskScheduller.domain.*;
import com.taskScheduller.domain.enums.ActionType;
import com.taskScheduller.domain.enums.StepStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public class WorkflowExecutor {

    private final Map<ActionType, ActionExecutor> executors;
    private final RetryBackoff retryBackoff;
    private final Sleeper sleeper;

    private enum StepExecutionResult {
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    public WorkflowExecutor(List<ActionExecutor> actionExecutors) {
        this(actionExecutors, RetryBackoff.DEFAULT_MAX_DELAY_MILLIS);
    }

    @Autowired
    public WorkflowExecutor(
            List<ActionExecutor> actionExecutors,
            @Value("${aris.executor.max-retry-backoff-millis:300000}") long maxRetryBackoffMillis
    ) {
        this(
                actionExecutors,
                RetryBackoff.withMaxDelay(maxRetryBackoffMillis),
                ThreadUtils::sleepQuietly
        );
    }

    WorkflowExecutor(
            List<ActionExecutor> actionExecutors,
            RetryBackoff retryBackoff,
            Sleeper sleeper
    ) {
        this.retryBackoff = Objects.requireNonNull(retryBackoff, "retryBackoff must not be null");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper must not be null");
        this.executors = new HashMap<>();

        for (ActionExecutor executor : actionExecutors) {
            executors.put(executor.supports(), executor);
        }
    }

    private StepExecutionResult runStepWithRetries(
            Step step,
            Execution execution
    ) {
        if (Thread.currentThread().isInterrupted()) {
            return StepExecutionResult.CANCELLED;
        }

        ActionExecutor executor = executors.get(step.getActionType());

        if (executor == null) {
            execution.addLog(new ExecutionLog(
                    step.getId(),
                    step.getName(),
                    StepStatus.FAILED,
                    "No executor registered for action type "
                            + step.getActionType(),
                    1
            ));

            return StepExecutionResult.FAILED;
        }

        int attempt = 0;

        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                return StepExecutionResult.CANCELLED;
            }

            attempt++;

            try {
                executor.execute(
                        new ActionContext(execution.getId(), step.getId()),
                        step.getConfig()
                );

                if (Thread.currentThread().isInterrupted()) {
                    return StepExecutionResult.CANCELLED;
                }

                execution.addLog(new ExecutionLog(
                        step.getId(),
                        step.getName(),
                        StepStatus.SUCCEEDED,
                        "Step completed successfully",
                        attempt
                ));

                return StepExecutionResult.SUCCEEDED;

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return StepExecutionResult.CANCELLED;

            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) {
                    return StepExecutionResult.CANCELLED;
                }

                boolean hasRetriesLeft = attempt <= step.getMaxRetries();

                if (!hasRetriesLeft) {
                    execution.addLog(new ExecutionLog(
                            step.getId(),
                            step.getName(),
                            StepStatus.FAILED,
                            e.getMessage(),
                            attempt
                    ));

                    return StepExecutionResult.FAILED;
                }

                // attempt 1 failed, so this is retry number 1, and so on.
                long delayMillis = retryBackoff.delayMillis(
                        step.getRetryBackoffMillis(),
                        attempt
                );

                execution.addLog(new ExecutionLog(
                        step.getId(),
                        step.getName(),
                        StepStatus.RETRYING,
                        e.getMessage() + " (retrying in " + delayMillis + " ms)",
                        attempt
                ));

                if (delayMillis > 0) {
                    sleeper.sleep(delayMillis);
                }

                if (Thread.currentThread().isInterrupted()) {
                    return StepExecutionResult.CANCELLED;
                }
            }
        }
    }

    public Execution execute(Workflow workflow) {
        return execute(workflow, new Execution(workflow.getId()));
    }

    public Execution execute(Workflow workflow, Execution execution) {
        execution.markRunning();

        boolean failed = false;
        boolean cancelled = false;

        for (Step step : workflow.getSteps()) {
            if (Thread.currentThread().isInterrupted()) {
                cancelled = true;
                break;
            }

            if (failed) {
                execution.addLog(new ExecutionLog(
                        step.getId(),
                        step.getName(),
                        StepStatus.SKIPPED,
                        "Skipped because a previous step failed",
                        1
                ));

                continue;
            }

            StepExecutionResult result = runStepWithRetries(
                    step,
                    execution
            );

            if (result == StepExecutionResult.FAILED) {
                failed = true;
            } else if (result == StepExecutionResult.CANCELLED) {
                cancelled = true;
                break;
            }
        }

        if (cancelled || Thread.currentThread().isInterrupted()) {
            execution.markCancelled();
        } else if (failed) {
            execution.markFailed();
        } else {
            execution.markSucceeded();
        }

        return execution;
    }
}
