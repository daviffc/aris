package com.taskScheduller.engine;

import com.taskScheduller.domain.Execution;
import com.taskScheduller.domain.Step;
import com.taskScheduller.domain.Trigger;
import com.taskScheduller.domain.Workflow;
import com.taskScheduller.domain.enums.ActionType;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks what the executor reports to Micrometer: the same observations that Spring Boot turns into
 * Prometheus timers and OpenTelemetry spans. A {@link SimpleMeterRegistry} stands in for Prometheus,
 * and a recording handler stands in for the tracer.
 */
class WorkflowExecutorObservationTest {

    private SimpleMeterRegistry meters;
    private List<Observation.Context> stopped;
    private ObservationRegistry observations;

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        stopped = new CopyOnWriteArrayList<>();
        observations = ObservationRegistry.create();
        observations.observationConfig()
                .observationHandler(new DefaultMeterObservationHandler(meters))
                .observationHandler(new ObservationHandler<>() {
                    @Override
                    public boolean supportsContext(Observation.Context context) {
                        return true;
                    }

                    @Override
                    public void onStop(Observation.Context context) {
                        stopped.add(context);
                    }
                });
    }

    private WorkflowExecutor executor(FakeActionExecutor action) {
        return new WorkflowExecutor(List.of(action), RetryBackoff.withMaxDelay(60_000), millis -> {
        }, observations);
    }

    private static Workflow workflowWith(Step... steps) {
        Workflow workflow = new Workflow("observed", "", Trigger.manual());
        for (Step step : steps) {
            workflow.addStep(step);
        }
        return workflow;
    }

    @Test
    void successfulExecution_isTimedWithItsOutcome() {
        FakeActionExecutor action = new FakeActionExecutor(ActionType.LOG_MESSAGE, 0);

        executor(action).execute(workflowWith(new Step("log", 1, ActionType.LOG_MESSAGE, Map.of(), 0, 0)));

        assertThat(meters.get("aris.execution").tag("outcome", "succeeded").timer().count()).isEqualTo(1);
        assertThat(meters.get("aris.step").tags("action", "LOG_MESSAGE", "outcome", "succeeded").timer().count())
                .isEqualTo(1);
        assertThat(meters.find("aris.step.retry").counter()).isNull();
    }

    @Test
    void retriesAreCounted_andAFailedStepFailsTheExecution() {
        FakeActionExecutor action = new FakeActionExecutor(ActionType.LOG_MESSAGE, 99);

        executor(action).execute(workflowWith(new Step("broken", 1, ActionType.LOG_MESSAGE, Map.of(), 2, 0)));

        assertThat(meters.get("aris.step.retry").tag("action", "LOG_MESSAGE").counter().count()).isEqualTo(2);
        assertThat(meters.get("aris.step").tag("outcome", "failed").timer().count()).isEqualTo(1);
        assertThat(meters.get("aris.execution").tag("outcome", "failed").timer().count()).isEqualTo(1);
    }

    @Test
    void stepObservations_areChildrenOfTheExecution_andIdsStayOutOfMetricTags() {
        FakeActionExecutor action = new FakeActionExecutor(ActionType.LOG_MESSAGE, 0);
        Workflow workflow = workflowWith(
                new Step("first", 1, ActionType.LOG_MESSAGE, Map.of(), 0, 0),
                new Step("second", 2, ActionType.LOG_MESSAGE, Map.of(), 0, 0));
        Execution execution = new Execution(workflow.getId());

        executor(action).execute(workflow, execution);

        Observation.Context executionContext = stopped.stream()
                .filter(context -> context.getName().equals(WorkflowExecutor.EXECUTION_OBSERVATION))
                .findFirst()
                .orElseThrow();
        List<Observation.Context> steps = stopped.stream()
                .filter(context -> context.getName().equals(WorkflowExecutor.STEP_OBSERVATION))
                .toList();

        assertThat(steps).hasSize(2);
        assertThat(steps).allSatisfy(step ->
                assertThat(step.getParentObservation().getContextView()).isSameAs(executionContext));
        assertThat(executionContext.getHighCardinalityKeyValue("aris.execution.id").getValue())
                .isEqualTo(execution.getId());
        assertThat(executionContext.getHighCardinalityKeyValue("aris.workflow.id").getValue())
                .isEqualTo(workflow.getId());

        // Ids are unbounded: as metric tags they would create one time series per execution.
        assertThat(meters.get("aris.execution").timer().getId().getTag("aris.execution.id")).isNull();
    }
}
