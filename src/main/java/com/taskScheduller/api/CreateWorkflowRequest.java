package com.taskScheduller.api;

import com.taskScheduller.domain.enums.TriggerType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Body of {@code POST /workflows}. A {@code CRON} workflow sets exactly one of
 * {@code intervalSeconds} or {@code cronExpression}; {@code cronZone} (an IANA zone such as
 * {@code America/Sao_Paulo}, default {@code UTC}) only applies to the expression.
 */
public record CreateWorkflowRequest(
        @NotBlank String name,
        String description,
        @NotNull TriggerType triggerType,
        Long intervalSeconds,
        @Size(max = 120) String cronExpression,
        @Size(max = 64) String cronZone,
        @NotEmpty @Valid List<StepRequest> steps
) {}
