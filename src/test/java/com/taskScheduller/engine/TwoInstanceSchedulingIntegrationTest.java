package com.taskScheduller.engine;

import com.taskScheduller.config.SchedulerProperties;
import com.taskScheduller.domain.ActionContext;
import com.taskScheduller.domain.ActionExecutor;
import com.taskScheduller.domain.Step;
import com.taskScheduller.domain.Trigger;
import com.taskScheduller.domain.Workflow;
import com.taskScheduller.domain.enums.ActionType;
import com.taskScheduller.domain.enums.TriggerType;
import com.taskScheduller.repository.ExecutionRepository;
import com.taskScheduller.repository.RunClaimStore;
import com.taskScheduller.repository.WorkflowRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two schedulers with different instance ids share one PostgreSQL database, the way two Aris
 * processes would. Each has its own polling thread, execution pool and heartbeat; only the database
 * is shared. The application's own scheduler is disabled, so these two are the only claimers.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class TwoInstanceSchedulingIntegrationTest {

    private static final Duration POLL = Duration.ofMillis(100);

    @Container
    static final PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("aris_two_instances")
                    .withUsername("aris_two_instances")
                    .withPassword("test_password");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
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

    private final List<Instance> instances = new ArrayList<>();

    @BeforeEach
    void cleanDatabase() {
        jdbcTemplate.update("DELETE FROM execution_logs");
        jdbcTemplate.update("DELETE FROM executions");
        jdbcTemplate.update("DELETE FROM workflow_steps");
        jdbcTemplate.update("DELETE FROM workflows");
    }

    @AfterEach
    void stopInstances() {
        for (Instance instance : instances) {
            instance.kill();
            instance.pool.shutdownNow();
        }
    }

    /**
     * Normal path: 20 workflows fire every second for about five seconds on two instances. Every
     * scheduled run is executed exactly once, by one instance, on its first attempt, and no workflow
     * gets two runs for the same slot.
     */
    @Test
    void twoInstancesShareTheScheduleAndNoRunExecutesTwice() throws Exception {
        for (int i = 0; i < 20; i++) {
            saveEverySecond("wf-" + i, Instant.now().minusSeconds(60));
        }

        Instance a = start("instance-a", Duration.ofSeconds(30), RecordingAction.free());
        Instance b = start("instance-b", Duration.ofSeconds(30), RecordingAction.free());

        Thread.sleep(5000);

        a.stopAndDrain();
        b.stopAndDrain();

        List<String> executedByA = a.action.executions();
        List<String> executedByB = b.action.executions();

        List<String> executed = new ArrayList<>(executedByA);
        executed.addAll(executedByB);

        // Both instances took part, and no execution ran on both or twice on one.
        assertThat(executedByA).isNotEmpty();
        assertThat(executedByB).isNotEmpty();
        assertThat(executed).doesNotHaveDuplicates();

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, workflow_id, status, attempt, owner_id, start_time FROM executions ORDER BY workflow_id, start_time");

        // Every claimed run finished on its first attempt and released its lease; nothing was taken over.
        assertThat(rows).hasSizeGreaterThanOrEqualTo(20);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("SUCCEEDED");
            assertThat(row.get("attempt")).isEqualTo(1);
            assertThat(row.get("owner_id")).isNull();
        });
        assertThat(new HashSet<>(executed))
                .isEqualTo(idsOf(rows));

        // One run per slot: two runs of the same workflow are at least about one interval apart.
        // A double claim of one slot would put two runs a few milliseconds apart.
        Map<String, List<Instant>> startsByWorkflow = new HashMap<>();
        for (Map<String, Object> row : rows) {
            startsByWorkflow
                    .computeIfAbsent((String) row.get("workflow_id"), id -> new ArrayList<>())
                    .add(((Timestamp) row.get("start_time")).toInstant());
        }
        assertThat(startsByWorkflow).hasSize(20);
        startsByWorkflow.forEach((workflowId, starts) -> {
            for (int i = 1; i < starts.size(); i++) {
                assertThat(Duration.between(starts.get(i - 1), starts.get(i)))
                        .as("gap between two runs of workflow %s", workflowId)
                        .isGreaterThanOrEqualTo(Duration.ofMillis(800));
            }
        });
    }

    /**
     * Failure path: instance A claims runs and starts their steps, then dies (its polling thread and
     * heartbeat stop while its steps are still in progress). Instance B takes every run back once the
     * lease expires and finishes it. When A's stuck steps finally return, their results are refused,
     * so no run is lost and none ends with the stale owner's result.
     */
    @Test
    void whenAnInstanceDiesMidRun_theOtherFinishesEveryRunAndTheStaleResultIsDiscarded() throws Exception {
        List<Workflow> workflows = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            workflows.add(saveEveryHour("hourly-" + i, Instant.now().minusSeconds(60)));
        }

        Duration shortLease = Duration.ofSeconds(2);

        CountDownLatch releaseA = new CountDownLatch(1);
        Instance a = start("instance-a", shortLease, RecordingAction.blockedUntil(releaseA));

        // A claims all three runs (four free slots) and is now stuck inside their first step.
        waitUntil(Duration.ofSeconds(10), () -> a.action.executions().size() == 3);
        assertThat(countRuns("RUNNING", "instance-a")).isEqualTo(3);

        a.kill();

        Instance b = start("instance-b", shortLease, RecordingAction.free());

        waitUntil(Duration.ofSeconds(20), () -> countRuns("SUCCEEDED", null) == 3);

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, workflow_id, status, attempt, owner_id FROM executions");

        assertThat(rows).hasSize(3);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("SUCCEEDED");
            assertThat(row.get("attempt")).isEqualTo(2);
            assertThat(row.get("owner_id")).isNull();
        });
        assertThat(rows).extracting(row -> row.get("workflow_id"))
                .containsExactlyInAnyOrderElementsOf(workflows.stream().map(Workflow::getId).toList());

        // B ran exactly the runs A had claimed: at-least-once, so those steps ran on both instances.
        assertThat(new HashSet<>(b.action.executions())).isEqualTo(new HashSet<>(a.action.executions()));
        assertThat(b.action.executions()).doesNotHaveDuplicates();

        // The recovered runs say in their logs that they started again on instance B.
        for (Map<String, Object> row : rows) {
            assertThat(executionRepository.findById((String) row.get("id")).orElseThrow().getLogs())
                    .anySatisfy(log -> assertThat(log.getMessage()).contains("instance-b"));
        }

        // A's stuck steps return now. Its completion is fenced by the attempt number and refused.
        releaseA.countDown();
        a.pool.shutdown();
        assertThat(a.pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        assertThat(jdbcTemplate.queryForList("SELECT status, attempt, owner_id FROM executions"))
                .hasSize(3)
                .allSatisfy(row -> {
                    assertThat(row.get("status")).isEqualTo("SUCCEEDED");
                    assertThat(row.get("attempt")).isEqualTo(2);
                    assertThat(row.get("owner_id")).isNull();
                });

        b.stopAndDrain();
    }

    private Instance start(String instanceId, Duration lease, RecordingAction action) {
        SchedulerProperties properties = new SchedulerProperties(
                true,
                POLL,
                lease,
                lease.dividedBy(4),
                4,
                3,
                instanceId
        );

        ExecutorService pool = Executors.newFixedThreadPool(4);

        WorkflowScheduller scheduler = new WorkflowScheduller(
                claims,
                workflowRepository,
                executionRepository,
                new WorkflowExecutor(List.of(action)),
                pool,
                properties
        );

        Instance instance = new Instance(scheduler, pool, action);
        instances.add(instance);
        scheduler.start();
        return instance;
    }

    private Workflow saveEverySecond(String name, Instant nextRunTime) {
        return saveCron(name, 1, nextRunTime);
    }

    private Workflow saveEveryHour(String name, Instant nextRunTime) {
        return saveCron(name, 3600, nextRunTime);
    }

    private Workflow saveCron(String name, long intervalSeconds, Instant nextRunTime) {
        return workflowRepository.save(Workflow.restore(
                UUID.randomUUID().toString(),
                name,
                "",
                Trigger.restore(TriggerType.CRON, intervalSeconds, nextRunTime),
                true,
                Instant.now(),
                List.of(Step.restore(UUID.randomUUID().toString(), "record", 1,
                        ActionType.LOG_MESSAGE, Map.of("message", "tick"), 0, 0))
        ));
    }

    private int countRuns(String status, String ownerId) {
        Integer count = ownerId == null
                ? jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM executions WHERE status = ? AND owner_id IS NULL",
                        Integer.class, status)
                : jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM executions WHERE status = ? AND owner_id = ?",
                        Integer.class, status, ownerId);
        return count == null ? 0 : count;
    }

    private static Set<String> idsOf(Collection<Map<String, Object>> rows) {
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> row : rows) {
            ids.add((String) row.get("id"));
        }
        return ids;
    }

    private static void waitUntil(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();

        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + timeout);
            }
            Thread.sleep(50);
        }
    }

    /** One simulated Aris process: its scheduler, its execution pool and the action it runs. */
    private record Instance(WorkflowScheduller scheduler, ExecutorService pool, RecordingAction action) {

        /** Stops polling and heartbeats, like a killed process; steps already running are left alone. */
        void kill() {
            scheduler.stop();
        }

        /** Stops polling, then waits for the runs already dispatched to finish. */
        void stopAndDrain() throws InterruptedException {
            scheduler.stop();
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    /** Records which execution each step ran for; optionally blocks until released. */
    private static final class RecordingAction implements ActionExecutor {

        private final ConcurrentLinkedQueue<String> executions = new ConcurrentLinkedQueue<>();
        private final CountDownLatch release;

        private RecordingAction(CountDownLatch release) {
            this.release = release;
        }

        static RecordingAction free() {
            return new RecordingAction(null);
        }

        static RecordingAction blockedUntil(CountDownLatch release) {
            return new RecordingAction(release);
        }

        List<String> executions() {
            return List.copyOf(executions);
        }

        @Override
        public ActionType supports() {
            return ActionType.LOG_MESSAGE;
        }

        @Override
        public void execute(Map<String, String> config) {
            throw new UnsupportedOperationException("the executor always passes a context");
        }

        @Override
        public void execute(ActionContext context, Map<String, String> config) throws InterruptedException {
            executions.add(context.executionId());

            if (release != null) {
                release.await();
            }
        }
    }
}
