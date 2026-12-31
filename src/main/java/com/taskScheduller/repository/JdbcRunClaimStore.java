package com.taskScheduller.repository;

import com.taskScheduller.domain.Execution;
import com.taskScheduller.domain.ExecutionLog;
import com.taskScheduller.domain.Trigger;
import com.taskScheduller.domain.enums.ExecutionStatus;
import com.taskScheduller.domain.enums.StepStatus;
import com.taskScheduller.domain.enums.TriggerType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Claims due runs with {@code SELECT ... FOR UPDATE SKIP LOCKED}, and takes back runs whose lease
 * expired with the same locking, so two instances recovering at once never take the same run.
 *
 * <p>Two instances polling at the same moment lock different workflow rows: a row locked by one
 * transaction is skipped by the other instead of waiting for it. When the claiming transaction
 * commits, the workflow's next run time is already in the future, so the same due slot cannot be
 * claimed again. All times come from the database clock, so instances with skewed clocks agree on
 * what is due.
 *
 * <p>Writes about a claimed run are fenced: {@link #startRun} and {@link #completeRun} only touch the
 * row while {@code owner_id} and {@code attempt} still match the claim. An instance that was paused
 * past its lease (a long GC pause, a network partition from the database) and comes back finds that
 * the run belongs to someone else, and its result is discarded instead of overwriting the new one.
 */
@Repository
public class JdbcRunClaimStore implements RunClaimStore {

    private final JdbcTemplate jdbcTemplate;
    private final ExecutionRepository executionRepository;

    public JdbcRunClaimStore(JdbcTemplate jdbcTemplate, ExecutionRepository executionRepository) {
        this.jdbcTemplate = jdbcTemplate;
        this.executionRepository = executionRepository;
    }

    @Override
    @Transactional
    public List<ClaimedRun> claimDueRuns(String ownerId, int limit, Duration lease) {
        Objects.requireNonNull(ownerId, "ownerId must not be null");
        Objects.requireNonNull(lease, "lease must not be null");

        if (limit <= 0) {
            return List.of();
        }

        List<DueWorkflow> due = jdbcTemplate.query(
                """
                SELECT id, interval_seconds, cron_expression, cron_zone, now() AS db_now
                FROM workflows
                WHERE enabled = TRUE
                  AND trigger_type = ?
                  AND next_run_time <= now()
                ORDER BY next_run_time, id
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> new DueWorkflow(
                        rs.getString("id"),
                        Trigger.restore(
                                TriggerType.CRON,
                                rs.getLong("interval_seconds"),
                                rs.getString("cron_expression"),
                                rs.getString("cron_zone"),
                                rs.getTimestamp("db_now").toInstant()
                        ),
                        rs.getTimestamp("db_now").toInstant()
                ),
                TriggerType.CRON.name(),
                limit
        );

        List<ClaimedRun> claimed = new ArrayList<>(due.size());

        for (DueWorkflow workflow : due) {
            // The next slot is computed from the database clock, never from this instance's clock.
            // Slots missed while no instance was running are not replayed one by one: the workflow
            // runs once now and then follows its schedule again.
            jdbcTemplate.update(
                    "UPDATE workflows SET next_run_time = ? WHERE id = ?",
                    Timestamp.from(workflow.trigger().nextRunAfter(workflow.databaseNow())),
                    workflow.id()
            );

            Execution execution = new Execution(workflow.id());

            jdbcTemplate.update(
                    """
                    INSERT INTO executions (
                        id,
                        workflow_id,
                        status,
                        start_time,
                        owner_id,
                        lease_expires_at
                    )
                    VALUES (?, ?, ?, ?, ?, now() + CAST(? AS DOUBLE PRECISION) * INTERVAL '1 millisecond')
                    """,
                    execution.getId(),
                    workflow.id(),
                    ExecutionStatus.PENDING.name(),
                    Timestamp.from(execution.getStartTime()),
                    ownerId,
                    lease.toMillis()
            );

            claimed.add(new ClaimedRun(execution.getId(), workflow.id(), execution.getStartTime()));
        }

        return claimed;
    }

    @Override
    @Transactional
    public int renewLeases(String ownerId, Duration lease) {
        Objects.requireNonNull(ownerId, "ownerId must not be null");
        Objects.requireNonNull(lease, "lease must not be null");

        return jdbcTemplate.update(
                """
                UPDATE executions
                SET lease_expires_at = now() + CAST(? AS DOUBLE PRECISION) * INTERVAL '1 millisecond'
                WHERE owner_id = ?
                  AND status IN (?, ?)
                """,
                lease.toMillis(),
                ownerId,
                ExecutionStatus.PENDING.name(),
                ExecutionStatus.RUNNING.name()
        );
    }

    @Override
    @Transactional
    public RecoveredRuns recoverExpiredRuns(String ownerId, int limit, Duration lease, int maxAttempts) {
        Objects.requireNonNull(ownerId, "ownerId must not be null");
        Objects.requireNonNull(lease, "lease must not be null");

        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }

        List<ExhaustedRun> exhausted = jdbcTemplate.query(
                """
                UPDATE executions e
                SET status = ?,
                    end_time = now(),
                    owner_id = NULL,
                    lease_expires_at = NULL
                FROM (
                    SELECT id
                    FROM executions
                    WHERE status IN (?, ?)
                      AND owner_id IS NOT NULL
                      AND lease_expires_at < now()
                      AND attempt >= ?
                    FOR UPDATE SKIP LOCKED
                ) expired
                WHERE e.id = expired.id
                RETURNING e.id, e.attempt
                """,
                (rs, rowNum) -> new ExhaustedRun(rs.getString("id"), rs.getInt("attempt")),
                ExecutionStatus.FAILED.name(),
                ExecutionStatus.PENDING.name(),
                ExecutionStatus.RUNNING.name(),
                maxAttempts
        );

        for (ExhaustedRun run : exhausted) {
            jdbcTemplate.update(
                    """
                    INSERT INTO execution_logs (
                        execution_id, step_id, step_name, status, message, attempt_number, created_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, now())
                    """,
                    run.id(),
                    ExecutionLog.RECOVERY_STEP_ID,
                    ExecutionLog.RECOVERY_STEP_NAME,
                    StepStatus.FAILED.name(),
                    "Lease expired on attempt %d of %d; the run is not retried again"
                            .formatted(run.attempt(), maxAttempts),
                    run.attempt()
            );
        }

        if (limit <= 0) {
            return new RecoveredRuns(List.of(), exhausted.size());
        }

        List<ClaimedRun> reclaimed = jdbcTemplate.query(
                """
                UPDATE executions e
                SET status = ?,
                    owner_id = ?,
                    lease_expires_at = now() + CAST(? AS DOUBLE PRECISION) * INTERVAL '1 millisecond',
                    attempt = e.attempt + 1
                FROM (
                    SELECT id
                    FROM executions
                    WHERE status IN (?, ?)
                      AND owner_id IS NOT NULL
                      AND lease_expires_at < now()
                      AND attempt < ?
                    ORDER BY lease_expires_at, id
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                ) expired
                WHERE e.id = expired.id
                RETURNING e.id, e.workflow_id, e.start_time, e.attempt
                """,
                (rs, rowNum) -> new ClaimedRun(
                        rs.getString("id"),
                        rs.getString("workflow_id"),
                        rs.getTimestamp("start_time").toInstant(),
                        rs.getInt("attempt")
                ),
                ExecutionStatus.PENDING.name(),
                ownerId,
                lease.toMillis(),
                ExecutionStatus.PENDING.name(),
                ExecutionStatus.RUNNING.name(),
                maxAttempts,
                limit
        );

        return new RecoveredRuns(reclaimed, exhausted.size());
    }

    @Override
    @Transactional
    public boolean startRun(ClaimedRun run, String ownerId) {
        Objects.requireNonNull(run, "run must not be null");
        Objects.requireNonNull(ownerId, "ownerId must not be null");

        return jdbcTemplate.update(
                """
                UPDATE executions
                SET status = ?
                WHERE id = ?
                  AND owner_id = ?
                  AND attempt = ?
                  AND status IN (?, ?)
                """,
                ExecutionStatus.RUNNING.name(),
                run.executionId(),
                ownerId,
                run.attempt(),
                ExecutionStatus.PENDING.name(),
                ExecutionStatus.RUNNING.name()
        ) == 1;
    }

    @Override
    @Transactional
    public boolean completeRun(ClaimedRun run, String ownerId, Execution execution) {
        Objects.requireNonNull(run, "run must not be null");
        Objects.requireNonNull(ownerId, "ownerId must not be null");
        Objects.requireNonNull(execution, "execution must not be null");

        if (!execution.getId().equals(run.executionId())) {
            throw new IllegalArgumentException("execution does not belong to the claimed run");
        }

        // Releasing the claim first locks the row, so the check and the write below are atomic.
        int released = jdbcTemplate.update(
                """
                UPDATE executions
                SET owner_id = NULL,
                    lease_expires_at = NULL
                WHERE id = ?
                  AND owner_id = ?
                  AND attempt = ?
                  AND status IN (?, ?)
                """,
                run.executionId(),
                ownerId,
                run.attempt(),
                ExecutionStatus.PENDING.name(),
                ExecutionStatus.RUNNING.name()
        );

        if (released != 1) {
            return false;
        }

        executionRepository.save(execution);
        return true;
    }

    private record ExhaustedRun(String id, int attempt) {
    }

    private record DueWorkflow(String id, Trigger trigger, Instant databaseNow) {
    }
}
