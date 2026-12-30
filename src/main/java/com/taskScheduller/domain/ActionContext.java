package com.taskScheduller.domain;

import java.util.Objects;

/**
 * What an action knows about the step it runs for.
 *
 * @param executionId the execution the step belongs to
 * @param stepId      the step being run
 */
public record ActionContext(String executionId, String stepId) {

    public ActionContext {
        Objects.requireNonNull(executionId, "executionId must not be null");
        Objects.requireNonNull(stepId, "stepId must not be null");
    }

    /**
     * Key that identifies one step of one execution. It stays the same across the retries of the step
     * and across the attempts of a scheduled run taken over after a lease expired, so a receiver that
     * stores it can recognise a repeated call and apply its effect once.
     */
    public String idempotencyKey() {
        return executionId + ":" + stepId;
    }
}
