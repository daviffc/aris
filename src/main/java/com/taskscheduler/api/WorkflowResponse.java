package com.taskscheduler.api;

import com.taskscheduler.domain.Trigger;
import com.taskscheduler.domain.Workflow;

import java.time.Instant;

public record WorkflowResponse(
        String id,
        String name,
        String description,
        boolean enabled,
        int stepCount,
        Long intervalSeconds,
        String cronExpression,
        String cronZone,
        Instant nextRunTime
) {
    public static WorkflowResponse from(Workflow workflow) {
        Trigger trigger = workflow.getTrigger();

        return new WorkflowResponse(
                workflow.getId(),
                workflow.getName(),
                workflow.getDescription(),
                workflow.isEnabled(),
                workflow.getSteps().size(),
                trigger.getIntervalSeconds() > 0 ? trigger.getIntervalSeconds() : null,
                trigger.getCronExpression(),
                trigger.getCronZone() == null ? null : trigger.getCronZone().getId(),
                trigger.getNextRunTime());
    }
}
