-- Scheduled runs are claimed in PostgreSQL so several Aris instances can share one database.
-- The instance that claims a run owns it until lease_expires_at; it renews the lease with a
-- heartbeat while the run is in progress. Manual runs have no owner and no lease.
ALTER TABLE executions
    ADD COLUMN owner_id VARCHAR(100),
    ADD COLUMN lease_expires_at TIMESTAMPTZ;

-- Heartbeats renew every in-progress run of one instance.
CREATE INDEX idx_executions_owner_in_progress
    ON executions(owner_id)
    WHERE status IN ('PENDING', 'RUNNING');
