package com.taskScheduller.repository;

import com.taskScheduller.domain.Execution;
import com.taskScheduller.domain.ExecutionLog;
import com.taskScheduller.domain.Step;
import com.taskScheduller.domain.Trigger;
import com.taskScheduller.domain.Workflow;
import com.taskScheduller.domain.enums.ActionType;
import com.taskScheduller.domain.enums.ExecutionStatus;
import com.taskScheduller.domain.enums.StepStatus;
import com.taskScheduller.domain.enums.TriggerType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class JdbcRunClaimStoreIntegrationTest {

    private static final Duration LEASE = Duration.ofSeconds(30);

    @Container
    static final PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("aris_claims")
                    .withUsername("aris_claims")
                    .withPassword("test_password");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        // The test drives the claim store itself; the application's own poller stays off.
        registry.add("aris.scheduler.enabled", () -> "false");
    }

    @Autowired
    private RunClaimStore claims;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private ExecutionRepository executionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanDatabase() {
        jdbcTemplate.update("DELETE FROM execution_logs");
        jdbcTemplate.update("DELETE FROM executions");
        jdbcTemplate.update("DELETE FROM workflow_steps");
        jdbcTemplate.update("DELETE FROM workflows");
    }

    private Workflow saveCron(String name, Instant nextRunTime, boolean enabled) {
        Workflow workflow = Workflow.restore(
                UUID.randomUUID().toString(),
                name,
                "",
                Trigger.restore(TriggerType.CRON, 60, nextRunTime),
                enabled,
                Instant.now(),
                List.of(Step.restore(UUID.randomUUID().toString(), "s", 1,
                        ActionType.LOG_MESSAGE, Map.of(), 0, 0))
        );
        return workflowRepository.save(workflow);
    }

    private Workflow saveManual() {
        Workflow workflow = new Workflow("manual", "", Trigger.manual());
        workflow.addStep(new Step("s", 1, ActionType.LOG_MESSAGE, Map.of(), 0, 0));
        return workflowRepository.save(workflow);
    }

    private static Instant past() {
        return Instant.now().minusSeconds(3600);
    }

    @Test
    void claimsOnlyEnabledCronWorkflowsThatAreDue() {
        Workflow due = saveCron("due", past(), true);
        saveCron("later", Instant.now().plusSeconds(3600), true);
        saveCron("disabled", past(), false);
        saveManual();

        List<ClaimedRun> claimed = claims.claimDueRuns("instance-a", 10, LEASE);

        assertThat(claimed).extracting(ClaimedRun::workflowId).containsExactly(due.getId());
    }

    @Test
    void claimInsertsAPendingExecutionWithOwnerAndLease_andMovesTheNextRunPastNow() {
        Workflow due = saveCron("due", past(), true);

        ClaimedRun run = claims.claimDueRuns("instance-a", 10, LEASE).getFirst();

        Map<String, Object> row = jdbcTemplate.queryForMap("""
                SELECT status,
                       owner_id,
                       lease_expires_at > now() + INTERVAL '25 seconds' AS lease_ok,
                       lease_expires_at <= now() + INTERVAL '31 seconds' AS lease_bounded
                FROM executions WHERE id = ?
                """, run.executionId());

        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("owner_id")).isEqualTo("instance-a");
        assertThat(row.get("lease_ok")).isEqualTo(true);
        assertThat(row.get("lease_bounded")).isEqualTo(true);

        Boolean movedPastNow = jdbcTemplate.queryForObject(
                "SELECT next_run_time > now() + INTERVAL '55 seconds' FROM workflows WHERE id = ?",
                Boolean.class, due.getId());
        assertThat(movedPastNow).isTrue();

        // The same due slot is gone: a second poll finds nothing.
        assertThat(claims.claimDueRuns("instance-b", 10, LEASE)).isEmpty();
    }

    @Test
    void cronExpressionWorkflowMovesToItsNextMatchAfterTheDatabaseClock() {
        Workflow hourly = workflowRepository.save(Workflow.restore(
                UUID.randomUUID().toString(),
                "hourly",
                "",
                Trigger.restore(TriggerType.CRON, 0, "0 0 * * * *", "UTC", past()),
                true,
                Instant.now(),
                List.of(Step.restore(UUID.randomUUID().toString(), "s", 1,
                        ActionType.LOG_MESSAGE, Map.of(), 0, 0))
        ));

        assertThat(claims.claimDueRuns("instance-a", 10, LEASE))
                .extracting(ClaimedRun::workflowId)
                .containsExactly(hourly.getId());

        // The next run is the top of the next hour: in the future, at most one hour away, and
        // not "one interval later" (the expression row stores interval_seconds = 0).
        Map<String, Object> next = jdbcTemplate.queryForMap("""
                SELECT next_run_time > now() AS in_future,
                       next_run_time <= now() + INTERVAL '1 hour' AS within_hour,
                       EXTRACT(MINUTE FROM next_run_time AT TIME ZONE 'UTC') AS minute,
                       EXTRACT(SECOND FROM next_run_time AT TIME ZONE 'UTC') AS second
                FROM workflows WHERE id = ?
                """, hourly.getId());

        assertThat(next.get("in_future")).isEqualTo(true);
        assertThat(next.get("within_hour")).isEqualTo(true);
        assertThat(((Number) next.get("minute")).intValue()).isZero();
        assertThat(((Number) next.get("second")).intValue()).isZero();

        // The restored workflow still carries its expression and zone.
        Trigger stored = workflowRepository.findById(hourly.getId()).orElseThrow().getTrigger();
        assertThat(stored.getCronExpression()).isEqualTo("0 0 * * * *");
        assertThat(stored.getCronZone().getId()).isEqualTo("UTC");
        assertThat(stored.getIntervalSeconds()).isZero();
    }

    @Test
    void databaseRejectsRowsThatMixIntervalAndCronExpression() {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO workflows (id, name, description, enabled, trigger_type, interval_seconds,
                                       cron_expression, cron_zone, next_run_time, created_at)
                VALUES (?, 'mixed', '', TRUE, 'CRON', 60, '0 0 * * * *', 'UTC', now(), now())
                """, UUID.randomUUID().toString()))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO workflows (id, name, description, enabled, trigger_type, interval_seconds,
                                       cron_expression, cron_zone, next_run_time, created_at)
                VALUES (?, 'none', '', TRUE, 'CRON', 0, NULL, NULL, now(), now())
                """, UUID.randomUUID().toString()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void respectsTheLimit() {
        for (int i = 0; i < 5; i++) {
            saveCron("due-" + i, past(), true);
        }

        assertThat(claims.claimDueRuns("instance-a", 2, LEASE)).hasSize(2);
        assertThat(claims.claimDueRuns("instance-a", 0, LEASE)).isEmpty();
        assertThat(claims.claimDueRuns("instance-a", 10, LEASE)).hasSize(3);
    }

    @Test
    void concurrentInstancesNeverClaimTheSameDueRunTwice() throws Exception {
        int workflows = 40;
        for (int i = 0; i < workflows; i++) {
            saveCron("due-" + i, past(), true);
        }

        int instances = 4;
        ExecutorService pool = Executors.newFixedThreadPool(instances);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<List<ClaimedRun>>> results = new ArrayList<>();

        try {
            for (int i = 0; i < instances; i++) {
                String owner = "instance-" + i;
                Callable<List<ClaimedRun>> poller = () -> {
                    go.await();
                    List<ClaimedRun> mine = new ArrayList<>();
                    for (int poll = 0; poll < 20; poll++) {
                        mine.addAll(claims.claimDueRuns(owner, 3, LEASE));
                    }
                    return mine;
                };
                results.add(pool.submit(poller));
            }

            go.countDown();

            List<ClaimedRun> all = new ArrayList<>();
            for (Future<List<ClaimedRun>> result : results) {
                all.addAll(result.get(60, TimeUnit.SECONDS));
            }

            Set<String> workflowIds = new HashSet<>();
            all.forEach(run -> workflowIds.add(run.workflowId()));

            assertThat(all).hasSize(workflows);
            assertThat(workflowIds).hasSize(workflows);

            Integer executions = jdbcTemplate.queryForObject("SELECT count(*) FROM executions", Integer.class);
            assertThat(executions).isEqualTo(workflows);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void renewLeases_extendsOnlyTheOwnersRunsThatAreStillInProgress() {
        saveCron("a", past(), true);
        saveCron("b", past(), true);

        ClaimedRun mine = claims.claimDueRuns("instance-a", 1, LEASE).getFirst();
        ClaimedRun theirs = claims.claimDueRuns("instance-b", 1, LEASE).getFirst();

        jdbcTemplate.update("UPDATE executions SET lease_expires_at = now() - INTERVAL '1 minute'");

        int renewed = claims.renewLeases("instance-a", LEASE);

        assertThat(renewed).isEqualTo(1);
        assertThat(leaseInFuture(mine.executionId())).isTrue();
        assertThat(leaseInFuture(theirs.executionId())).isFalse();

        jdbcTemplate.update(
                "UPDATE executions SET status = 'SUCCEEDED', lease_expires_at = now() - INTERVAL '1 minute' WHERE id = ?",
                mine.executionId());

        assertThat(claims.renewLeases("instance-a", LEASE)).isZero();
        assertThat(leaseInFuture(mine.executionId())).isFalse();
    }

    @Test
    void savingAnExecutionDoesNotClearItsOwnerOrLease() {
        saveCron("a", past(), true);
        ClaimedRun run = claims.claimDueRuns("instance-a", 1, LEASE).getFirst();

        Execution execution = Execution.restore(
                run.executionId(), run.workflowId(), ExecutionStatus.PENDING, run.startTime(), null, List.of());
        execution.markRunning();
        executionRepository.save(execution);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, owner_id, lease_expires_at IS NOT NULL AS has_lease FROM executions WHERE id = ?",
                run.executionId());
        assertThat(row.get("status")).isEqualTo("RUNNING");
        assertThat(row.get("owner_id")).isEqualTo("instance-a");
        assertThat(row.get("has_lease")).isEqualTo(true);
    }

    private void expireLease(String executionId) {
        jdbcTemplate.update(
                "UPDATE executions SET lease_expires_at = now() - INTERVAL '1 second' WHERE id = ?", executionId);
    }

    @Test
    void recoverExpiredRuns_takesOverRunsWhoseLeaseExpired_andBumpsTheAttempt() {
        saveCron("crashed", past(), true);
        saveCron("alive", past(), true);
        ClaimedRun crashed = claims.claimDueRuns("instance-a", 1, LEASE).getFirst();
        ClaimedRun alive = claims.claimDueRuns("instance-a", 1, LEASE).getFirst();
        jdbcTemplate.update("UPDATE executions SET status = 'RUNNING' WHERE id = ?", crashed.executionId());
        expireLease(crashed.executionId());

        RecoveredRuns recovered = claims.recoverExpiredRuns("instance-b", 10, LEASE, 3);

        assertThat(recovered.failed()).isZero();
        assertThat(recovered.reclaimed()).hasSize(1);
        ClaimedRun takenOver = recovered.reclaimed().getFirst();
        assertThat(takenOver.executionId()).isEqualTo(crashed.executionId());
        assertThat(takenOver.workflowId()).isEqualTo(crashed.workflowId());
        assertThat(takenOver.attempt()).isEqualTo(2);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, owner_id, attempt FROM executions WHERE id = ?", crashed.executionId());
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("owner_id")).isEqualTo("instance-b");
        assertThat(row.get("attempt")).isEqualTo(2);
        assertThat(leaseInFuture(crashed.executionId())).isTrue();

        // A run whose lease is still valid belongs to a live instance and is left alone.
        Map<String, Object> untouched = jdbcTemplate.queryForMap(
                "SELECT owner_id, attempt FROM executions WHERE id = ?", alive.executionId());
        assertThat(untouched.get("owner_id")).isEqualTo("instance-a");
        assertThat(untouched.get("attempt")).isEqualTo(1);
    }

    @Test
    void recoverExpiredRuns_failsRunsThatUsedAllAttempts_evenWithNoFreeSlot() {
        saveCron("poison", past(), true);
        ClaimedRun run = claims.claimDueRuns("instance-a", 1, LEASE).getFirst();
        jdbcTemplate.update("UPDATE executions SET attempt = 3 WHERE id = ?", run.executionId());
        expireLease(run.executionId());

        RecoveredRuns recovered = claims.recoverExpiredRuns("instance-b", 0, LEASE, 3);

        assertThat(recovered.reclaimed()).isEmpty();
        assertThat(recovered.failed()).isEqualTo(1);

        Map<String, Object> row = jdbcTemplate.queryForMap("""
                SELECT status, owner_id, lease_expires_at IS NULL AS no_lease, end_time IS NOT NULL AS ended
                FROM executions WHERE id = ?
                """, run.executionId());
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("owner_id")).isNull();
        assertThat(row.get("no_lease")).isEqualTo(true);
        assertThat(row.get("ended")).isEqualTo(true);

        Execution failed = executionRepository.findById(run.executionId()).orElseThrow();
        assertThat(failed.getLogs()).hasSize(1);
        ExecutionLog log = failed.getLogs().getFirst();
        assertThat(log.getStepId()).isEqualTo(ExecutionLog.RECOVERY_STEP_ID);
        assertThat(log.getStatus()).isEqualTo(StepStatus.FAILED);
        assertThat(log.getAttemptNumber()).isEqualTo(3);
    }

    @Test
    void recoverExpiredRuns_ignoresManualRunsAndFinishedRuns() {
        Workflow manual = saveManual();
        Execution manualRun = new Execution(manual.getId());
        manualRun.markRunning();
        executionRepository.save(manualRun);

        saveCron("done", past(), true);
        ClaimedRun done = claims.claimDueRuns("instance-a", 1, LEASE).getFirst();
        jdbcTemplate.update(
                "UPDATE executions SET status = 'SUCCEEDED', lease_expires_at = now() - INTERVAL '1 minute' WHERE id = ?",
                done.executionId());

        RecoveredRuns recovered = claims.recoverExpiredRuns("instance-b", 10, LEASE, 1);

        assertThat(recovered.reclaimed()).isEmpty();
        assertThat(recovered.failed()).isZero();
        assertThat(executionRepository.findById(manualRun.getId()).orElseThrow().getStatus())
                .isEqualTo(ExecutionStatus.RUNNING);
    }

    @Test
    void concurrentRecoveriesNeverTakeTheSameRunTwice() throws Exception {
        int runs = 20;
        for (int i = 0; i < runs; i++) {
            saveCron("crashed-" + i, past(), true);
        }
        claims.claimDueRuns("dead-instance", runs, LEASE);
        jdbcTemplate.update("UPDATE executions SET lease_expires_at = now() - INTERVAL '1 second'");

        int instances = 4;
        ExecutorService pool = Executors.newFixedThreadPool(instances);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<List<ClaimedRun>>> results = new ArrayList<>();

        try {
            for (int i = 0; i < instances; i++) {
                String owner = "survivor-" + i;
                Callable<List<ClaimedRun>> recoverer = () -> {
                    go.await();
                    List<ClaimedRun> mine = new ArrayList<>();
                    for (int poll = 0; poll < 10; poll++) {
                        mine.addAll(claims.recoverExpiredRuns(owner, 3, LEASE, 3).reclaimed());
                    }
                    return mine;
                };
                results.add(pool.submit(recoverer));
            }

            go.countDown();

            List<ClaimedRun> all = new ArrayList<>();
            for (Future<List<ClaimedRun>> result : results) {
                all.addAll(result.get(60, TimeUnit.SECONDS));
            }

            Set<String> executionIds = new HashSet<>();
            all.forEach(run -> executionIds.add(run.executionId()));

            assertThat(all).hasSize(runs);
            assertThat(executionIds).hasSize(runs);
            assertThat(all).allMatch(run -> run.attempt() == 2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void previousOwner_cannotStartOrCompleteARunThatWasTakenOver() {
        saveCron("a", past(), true);
        ClaimedRun first = claims.claimDueRuns("instance-a", 1, LEASE).getFirst();
        assertThat(claims.startRun(first, "instance-a")).isTrue();
        expireLease(first.executionId());

        ClaimedRun second = claims.recoverExpiredRuns("instance-b", 1, LEASE, 3).reclaimed().getFirst();

        // instance-a was only paused: it comes back and tries to record its result.
        Execution stale = Execution.restore(
                first.executionId(), first.workflowId(), ExecutionStatus.RUNNING, first.startTime(), null, List.of());
        stale.markSucceeded();

        assertThat(claims.startRun(first, "instance-a")).isFalse();
        assertThat(claims.completeRun(first, "instance-a", stale)).isFalse();
        // Same owner name but an old attempt is refused too: the attempt is the fencing token.
        assertThat(claims.completeRun(first, "instance-b", stale)).isFalse();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, owner_id FROM executions WHERE id = ?", first.executionId());
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("owner_id")).isEqualTo("instance-b");

        assertThat(claims.startRun(second, "instance-b")).isTrue();

        Execution fresh = Execution.restore(
                second.executionId(), second.workflowId(), ExecutionStatus.RUNNING, second.startTime(), null, List.of());
        fresh.addLog(new ExecutionLog("step-1", "s", StepStatus.SUCCEEDED, "ok", 1));
        fresh.markSucceeded();

        assertThat(claims.completeRun(second, "instance-b", fresh)).isTrue();

        Map<String, Object> finished = jdbcTemplate.queryForMap("""
                SELECT status, owner_id, lease_expires_at IS NULL AS no_lease, end_time IS NOT NULL AS ended
                FROM executions WHERE id = ?
                """, first.executionId());
        assertThat(finished.get("status")).isEqualTo("SUCCEEDED");
        assertThat(finished.get("owner_id")).isNull();
        assertThat(finished.get("no_lease")).isEqualTo(true);
        assertThat(finished.get("ended")).isEqualTo(true);
        assertThat(executionRepository.findById(first.executionId()).orElseThrow().getLogs()).hasSize(1);

        // Completed runs are never renewed nor recovered again.
        expireLease(first.executionId());
        assertThat(claims.recoverExpiredRuns("instance-c", 10, LEASE, 3).reclaimed()).isEmpty();
    }

    private boolean leaseInFuture(String executionId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT lease_expires_at > now() FROM executions WHERE id = ?", Boolean.class, executionId));
    }
}
