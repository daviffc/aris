package com.taskScheduller.engine;

import com.taskScheduller.config.SchedulerProperties;
import com.taskScheduller.domain.ActionExecutor;
import com.taskScheduller.domain.Execution;
import com.taskScheduller.domain.ExecutionLog;
import com.taskScheduller.domain.Step;
import com.taskScheduller.domain.Trigger;
import com.taskScheduller.domain.Workflow;
import com.taskScheduller.domain.enums.ActionType;
import com.taskScheduller.domain.enums.ExecutionStatus;
import com.taskScheduller.domain.enums.StepStatus;
import com.taskScheduller.repository.ClaimedRun;
import com.taskScheduller.repository.ExecutionRepository;
import com.taskScheduller.repository.RecoveredRuns;
import com.taskScheduller.repository.RunClaimStore;
import com.taskScheduller.repository.WorkflowRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowSchedullerTest {

    private static final String INSTANCE = "test-instance";

    /**
     * Claim store fed by the test: every poll takes up to {@code limit} runs from a queue, expired runs
     * first. Completed runs are written to the execution repository unless the test made the claim lost.
     */
    private static class FakeClaimStore implements RunClaimStore {
        final ConcurrentLinkedQueue<ClaimedRun> due = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<ClaimedRun> expired = new ConcurrentLinkedQueue<>();
        final Set<String> lostBeforeStart = ConcurrentHashMap.newKeySet();
        final Set<String> lostBeforeCompletion = ConcurrentHashMap.newKeySet();
        final List<Integer> requestedLimits = new CopyOnWriteArrayList<>();
        final AtomicInteger claimFailuresLeft = new AtomicInteger();
        final AtomicInteger renewals = new AtomicInteger();
        final AtomicInteger discardedResults = new AtomicInteger();
        private final RecordingExecutionRepository executions;

        FakeClaimStore(RecordingExecutionRepository executions) {
            this.executions = executions;
        }

        @Override
        public List<ClaimedRun> claimDueRuns(String ownerId, int limit, Duration lease) {
            requestedLimits.add(limit);

            if (claimFailuresLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new RuntimeException("database unavailable");
            }

            List<ClaimedRun> claimed = new ArrayList<>();
            ClaimedRun next;
            while (claimed.size() < limit && (next = due.poll()) != null) {
                claimed.add(next);
            }
            return claimed;
        }

        @Override
        public int renewLeases(String ownerId, Duration lease) {
            renewals.incrementAndGet();
            return 0;
        }

        @Override
        public RecoveredRuns recoverExpiredRuns(String ownerId, int limit, Duration lease, int maxAttempts) {
            List<ClaimedRun> reclaimed = new ArrayList<>();
            ClaimedRun next;
            while (reclaimed.size() < limit && (next = expired.poll()) != null) {
                reclaimed.add(next);
            }
            return new RecoveredRuns(reclaimed, 0);
        }

        @Override
        public boolean startRun(ClaimedRun run, String ownerId) {
            return !lostBeforeStart.contains(run.executionId());
        }

        @Override
        public boolean completeRun(ClaimedRun run, String ownerId, Execution execution) {
            if (lostBeforeStart.contains(run.executionId()) || lostBeforeCompletion.contains(run.executionId())) {
                discardedResults.incrementAndGet();
                return false;
            }
            executions.save(execution);
            return true;
        }

        ClaimedRun add(String workflowId) {
            ClaimedRun run = new ClaimedRun(UUID.randomUUID().toString(), workflowId, Instant.now());
            due.add(run);
            return run;
        }

        ClaimedRun addExpired(String workflowId, int attempt) {
            ClaimedRun run = new ClaimedRun(UUID.randomUUID().toString(), workflowId, Instant.now(), attempt);
            expired.add(run);
            return run;
        }
    }

    /** Execution repository that keeps the last saved state of each execution. */
    private static class RecordingExecutionRepository implements ExecutionRepository {
        final Map<String, ExecutionStatus> lastStatus = new ConcurrentHashMap<>();
        final Map<String, List<ExecutionLog>> lastLogs = new ConcurrentHashMap<>();

        @Override
        public Execution save(Execution execution) {
            lastLogs.put(execution.getId(), List.copyOf(execution.getLogs()));
            lastStatus.put(execution.getId(), execution.getStatus());
            return execution;
        }

        @Override
        public Optional<Execution> findById(String id) {
            return Optional.empty();
        }

        @Override
        public List<Execution> findByWorkflowId(String workflowId) {
            return List.of();
        }
    }

    private static class MapWorkflowRepository implements WorkflowRepository {
        final Map<String, Workflow> workflows = new ConcurrentHashMap<>();

        @Override
        public Workflow save(Workflow workflow) {
            workflows.put(workflow.getId(), workflow);
            return workflow;
        }

        @Override
        public Optional<Workflow> findById(String id) {
            return Optional.ofNullable(workflows.get(id));
        }

        @Override
        public List<Workflow> findAll() {
            return List.copyOf(workflows.values());
        }
    }

    /** Action that blocks until released and records which thread ran it. */
    private static class BlockingAction implements ActionExecutor {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger started = new AtomicInteger();
        final List<String> threads = new CopyOnWriteArrayList<>();

        @Override
        public ActionType supports() {
            return ActionType.LOG_MESSAGE;
        }

        @Override
        public void execute(Map<String, String> config) throws Exception {
            threads.add(Thread.currentThread().getName());
            started.incrementAndGet();
            release.await(10, TimeUnit.SECONDS);
        }
    }

    private final RecordingExecutionRepository executions = new RecordingExecutionRepository();
    private final FakeClaimStore claims = new FakeClaimStore(executions);
    private final MapWorkflowRepository workflows = new MapWorkflowRepository();
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private WorkflowScheduller scheduler;

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.stop();
        }
        pool.shutdownNow();
    }

    private WorkflowScheduller start(ActionExecutor action, int maxConcurrentRuns) {
        SchedulerProperties properties = new SchedulerProperties(
                true,
                Duration.ofMillis(20),
                Duration.ofSeconds(5),
                Duration.ofMillis(50),
                maxConcurrentRuns,
                3,
                INSTANCE
        );
        scheduler = new WorkflowScheduller(
                claims, workflows, executions, new WorkflowExecutor(List.of(action)), pool, properties);
        scheduler.start();
        return scheduler;
    }

    private Workflow savedWorkflow() {
        Workflow workflow = new Workflow("w", "", Trigger.cron(60));
        workflow.addStep(new Step("s", 1, ActionType.LOG_MESSAGE, Map.of(), 0, 0));
        return workflows.save(workflow);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).as("condition reached within 5 seconds").isTrue();
    }

    @Test
    void claimedRun_isExecutedAndSavedAsSucceeded() throws Exception {
        ClaimedRun run = claims.add(savedWorkflow().getId());

        start(new FakeActionExecutor(ActionType.LOG_MESSAGE, 0), 4);

        await(() -> executions.lastStatus.get(run.executionId()) == ExecutionStatus.SUCCEEDED);
    }

    @Test
    void stepsRunOnTheExecutionPool_notOnTheSchedulerThread() throws Exception {
        BlockingAction action = new BlockingAction();
        claims.add(savedWorkflow().getId());

        start(action, 4);
        await(() -> action.started.get() == 1);
        action.release.countDown();

        assertThat(action.threads).noneMatch(name -> name.equals("aris-workflow-scheduler"));
    }

    @Test
    void neverClaimsMoreRunsThanFreeSlots() throws Exception {
        BlockingAction action = new BlockingAction();
        Workflow workflow = savedWorkflow();
        for (int i = 0; i < 3; i++) {
            claims.add(workflow.getId());
        }

        WorkflowScheduller started = start(action, 2);
        await(() -> action.started.get() == 2);
        Thread.sleep(200);

        // Two runs hold both slots: the third stays unclaimed and no poll asked for more than 2.
        assertThat(action.started.get()).isEqualTo(2);
        assertThat(claims.due).hasSize(1);
        assertThat(claims.requestedLimits).allMatch(limit -> limit <= 2);
        assertThat(started.freeSlots()).isZero();

        action.release.countDown();
        await(() -> claims.due.isEmpty() && executions.lastStatus.size() == 3);
        await(() -> started.freeSlots() == 2);
    }

    @Test
    void keepsPolling_afterTheClaimFails() throws Exception {
        claims.claimFailuresLeft.set(3);
        ClaimedRun run = claims.add(savedWorkflow().getId());

        start(new FakeActionExecutor(ActionType.LOG_MESSAGE, 0), 4);

        // The database was down for three polls; the run is claimed on a later poll and no slot leaked.
        await(() -> executions.lastStatus.get(run.executionId()) == ExecutionStatus.SUCCEEDED);
        await(() -> scheduler.freeSlots() == 4);
    }

    @Test
    void runOfADeletedWorkflow_isMarkedFailed() throws Exception {
        ClaimedRun run = claims.add(UUID.randomUUID().toString());

        start(new FakeActionExecutor(ActionType.LOG_MESSAGE, 0), 4);

        await(() -> executions.lastStatus.get(run.executionId()) == ExecutionStatus.FAILED);
        await(() -> scheduler.freeSlots() == 4);
    }

    @Test
    void renewsLeasesOnEveryHeartbeat() throws Exception {
        start(new FakeActionExecutor(ActionType.LOG_MESSAGE, 0), 4);

        await(() -> claims.renewals.get() >= 3);
    }

    @Test
    void runTakenOverAfterAnExpiredLease_isExecutedAgain_withARecoveryLogLine() throws Exception {
        ClaimedRun run = claims.addExpired(savedWorkflow().getId(), 2);

        start(new FakeActionExecutor(ActionType.LOG_MESSAGE, 0), 4);

        await(() -> executions.lastStatus.get(run.executionId()) == ExecutionStatus.SUCCEEDED);

        List<ExecutionLog> logs = executions.lastLogs.get(run.executionId());
        assertThat(logs).hasSize(2);
        assertThat(logs.getFirst().getStepId()).isEqualTo(ExecutionLog.RECOVERY_STEP_ID);
        assertThat(logs.getFirst().getAttemptNumber()).isEqualTo(2);
        assertThat(logs.get(1).getStatus()).isEqualTo(StepStatus.SUCCEEDED);
    }

    @Test
    void expiredRunsAreTakenBeforeNewDueRuns_andUseTheSameSlots() throws Exception {
        BlockingAction action = new BlockingAction();
        Workflow workflow = savedWorkflow();
        claims.addExpired(workflow.getId(), 2);
        claims.addExpired(workflow.getId(), 3);
        claims.add(workflow.getId());

        WorkflowScheduller started = start(action, 2);
        await(() -> action.started.get() == 2);
        Thread.sleep(200);

        // Both slots went to the recovered runs; the new due run waits for a free slot.
        assertThat(claims.expired).isEmpty();
        assertThat(claims.due).hasSize(1);
        assertThat(started.freeSlots()).isZero();

        action.release.countDown();
        await(() -> claims.due.isEmpty() && executions.lastStatus.size() == 3);
    }

    @Test
    void resultOfARunWhoseClaimWasLost_isDiscarded_andTheSlotIsFreed() throws Exception {
        ClaimedRun run = claims.add(savedWorkflow().getId());
        claims.lostBeforeCompletion.add(run.executionId());
        FakeActionExecutor action = new FakeActionExecutor(ActionType.LOG_MESSAGE, 0);

        start(action, 4);

        await(() -> claims.discardedResults.get() == 1);
        await(() -> scheduler.freeSlots() == 4);
        assertThat(action.getCalls()).isEqualTo(1);
        assertThat(executions.lastStatus).doesNotContainKey(run.executionId());
    }

    @Test
    void runTakenOverBeforeItStarted_isNotExecuted() throws Exception {
        ClaimedRun run = claims.add(savedWorkflow().getId());
        claims.lostBeforeStart.add(run.executionId());
        FakeActionExecutor action = new FakeActionExecutor(ActionType.LOG_MESSAGE, 0);

        start(action, 4);

        await(() -> claims.due.isEmpty());
        await(() -> scheduler.freeSlots() == 4);
        Thread.sleep(100);
        assertThat(action.getCalls()).isZero();
        assertThat(executions.lastStatus).doesNotContainKey(run.executionId());
    }
}
