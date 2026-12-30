package com.taskScheduller.repository;

import com.taskScheduller.domain.Execution;
import com.taskScheduller.domain.enums.ExecutionStatus;
import com.taskScheduller.domain.enums.TriggerType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Claims due runs with {@code SELECT ... FOR UPDATE SKIP LOCKED}.
 *
 * <p>Two instances polling at the same moment lock different workflow rows: a row locked by one
 * transaction is skipped by the other instead of waiting for it. When the claiming transaction
 * commits, the workflow's next run time is already in the future, so the same due slot cannot be
 * claimed again. All times come from the database clock, so instances with skewed clocks agree on
 * what is due.
 */
@Repository
public class JdbcRunClaimStore implements RunClaimStore {

    private final JdbcTemplate jdbcTemplate;

    public JdbcRunClaimStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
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
                SELECT id, interval_seconds
                FROM workflows
                WHERE enabled = TRUE
                  AND trigger_type = ?
                  AND next_run_time <= now()
                ORDER BY next_run_time, id
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> new DueWorkflow(rs.getString("id"), rs.getLong("interval_seconds")),
                TriggerType.CRON.name(),
                limit
        );

        List<ClaimedRun> claimed = new ArrayList<>(due.size());

        for (DueWorkflow workflow : due) {
            jdbcTemplate.update(
                    "UPDATE workflows SET next_run_time = now() + CAST(? AS DOUBLE PRECISION) * INTERVAL '1 second' WHERE id = ?",
                    workflow.intervalSeconds(),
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

    private record DueWorkflow(String id, long intervalSeconds) {
    }
}
