-- A scheduled run whose instance died is taken back once its lease expires (JdbcRunClaimStore).
-- attempt counts how many times the run was claimed. It is also the fencing token: an instance
-- only writes the result of a run while owner_id and attempt are still the ones it claimed, so a
-- slow instance that lost its lease cannot overwrite the result of the instance that took over.
ALTER TABLE executions
    ADD COLUMN attempt INTEGER NOT NULL DEFAULT 1;

-- Recovery looks for in-progress runs whose lease is in the past.
CREATE INDEX idx_executions_lease_in_progress
    ON executions(lease_expires_at)
    WHERE status IN ('PENDING', 'RUNNING') AND owner_id IS NOT NULL;
