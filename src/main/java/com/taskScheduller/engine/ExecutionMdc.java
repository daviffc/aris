package com.taskScheduller.engine;

/**
 * Keys put in the SLF4J MDC while an execution runs, so every log line written on that
 * thread (including the ones from action executors) carries the workflow and execution ids.
 * The pattern in {@code application.yml} prints them.
 */
public final class ExecutionMdc {

    public static final String WORKFLOW_ID = "workflowId";
    public static final String EXECUTION_ID = "executionId";

    private ExecutionMdc() {
    }
}
