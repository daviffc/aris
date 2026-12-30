package com.taskScheduller.domain;

import com.taskScheduller.domain.enums.ActionType;

import java.util.Map;

public interface ActionExecutor {
    ActionType supports();

    void execute(Map<String, String> config) throws Exception;

    /**
     * Runs the action for one step of an execution. {@link com.taskScheduller.engine.WorkflowExecutor}
     * calls this method; actions that need to know which step they run for (for example to send an
     * idempotency key) override it. The default ignores the context.
     */
    default void execute(ActionContext context, Map<String, String> config) throws Exception {
        execute(config);
    }
}
