
package com.taskScheduller.engine;

import com.taskScheduller.domain.*;
import com.taskScheduller.domain.enums.ActionType;
import com.taskScheduller.domain.enums.StepStatus;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Runs the steps of one execution in order, with retries per step.
 *
 * <p>Every execution and every step is a Micrometer {@link Observation}. With Spring Boot Actuator,
 * one observation becomes both a timer and a trace span:
 * <ul>
 *   <li>{@value #EXECUTION_OBSERVATION}: one per execution, tagged {@code outcome} (succeeded, failed,
 *       cancelled); the span carries the workflow and execution ids.</li>
 *   <li>{@value #STEP_OBSERVATION}: one per step, child of the execution span, tagged {@code action}
 *       and {@code outcome}. Each scheduled retry is a {@code retry} event, which Micrometer counts as
 *       {@code aris.step.retry}.</li>
 * </ul>
 * Ids are high-cardinality values: they go to the span, never to a metric tag.
 */
@Component
public class WorkflowExecutor {

    static final String EXECUTION_OBSERVATION = "aris.execution";
    static final String STEP_OBSERVATION = "aris.step";

    private static final Observation.Event RETRY_EVENT = Observation.Event.of("retry", "step retry scheduled");

    private final Map<ActionType, ActionExecutor> executors;
    private final RetryBackoff retryBackoff;
    private final Sleeper sleeper;
    private final ObservationRegistry observations;

    private enum StepExecutionResult {
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    public WorkflowExecutor(List<ActionExecutor> actionExecutors) {
        this(actionExecutors, RetryBackoff.DEFAULT_MAX_DELAY_MILLIS);
    }

    public WorkflowExecutor(List<ActionExecutor> actionExecutors, long maxRetryBackoffMillis) {
        this(actionExecutors, maxRetryBackoffMillis, ObservationRegistry.NOOP);
    }

    @Autowired
    public WorkflowExecutor(
            List<ActionExecutor> actionExecutors,
            @Value("${aris.executor.max-retry-backoff-millis:300000}") long maxRetryBackoffMillis,
            ObservationRegistry observations
    ) {
        this(
                actionExecutors,
                RetryBackoff.withMaxDelay(maxRetryBackoffMillis),
                ThreadUtils::sleepQuietly,
                observations
        );
    }

    WorkflowExecutor(
            List<ActionExecutor> actionExecutors,
            RetryBackoff retryBackoff,
            Sleeper sleeper
    ) {
        this(actionExecutors, retryBackoff, sleeper, ObservationRegistry.NOOP);
    }

    WorkflowExecutor(
            List<ActionExecutor> actionExecutors,
            RetryBackoff retryBackoff,
            Sleeper sleeper,
            ObservationRegistry observations
    ) {
        this.retryBackoff = Objects.requireNonNull(retryBackoff, "retryBackoff must not be null");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper must not be null");
        this.observations = Objects.requireNonNull(observations, "observations must not be null");
        this.executors = new HashMap<>();

        for (ActionExecutor executor : actionExecutors) {
            executors.put(executor.supports(), executor);
        }
    }

    private StepExecutionResult runStep(Step step, Execution execution) {
        Observation observation = Observation.createNotStarted(STEP_OBSERVATION, observations)
                .contextualName("step " + step.getName())
                .lowCardinalityKeyValue("action", String.valueOf(step.getActionType()))
                .highCardinalityKeyValue("aris.step.id", String.valueOf(step.getId()))
                .start();

        StepExecutionResult result = StepExecutionResult.FAILED;

        try (Observation.Scope ignored = observation.openScope()) {
            result = runStepWithRetries(step, execution, observation);
            return result;
        } catch (RuntimeException e) {
            observation.error(e);
            throw e;
        } finally {
            observation.lowCardinalityKeyValue("outcome", result.name().toLowerCase(Locale.ROOT));
            observation.stop();
        }
    }

    private StepExecutionResult runStepWithRetries(
            Step step,
            Execution execution,
            Observation observation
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

                observation.event(RETRY_EVENT);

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
        Observation observation = Observation.createNotStarted(EXECUTION_OBSERVATION, observations)
                .contextualName("execute workflow")
                .highCardinalityKeyValue("aris.workflow.id", String.valueOf(workflow.getId()))
                .highCardinalityKeyValue("aris.execution.id", String.valueOf(execution.getId()))
                .start();

        try (Observation.Scope ignored = observation.openScope()) {
            return runSteps(workflow, execution);
        } catch (RuntimeException e) {
            observation.error(e);
            throw e;
        } finally {
            observation.lowCardinalityKeyValue("outcome", String.valueOf(execution.getStatus()).toLowerCase(Locale.ROOT));
            observation.stop();
        }
    }

    private Execution runSteps(Workflow workflow, Execution execution) {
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

            StepExecutionResult result = runStep(step, execution);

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
