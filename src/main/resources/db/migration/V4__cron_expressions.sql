-- A CRON workflow is scheduled either by a fixed interval (interval_seconds > 0) or by a cron
-- expression evaluated in a time zone (interval_seconds = 0). Existing rows keep their interval.
ALTER TABLE workflows
    ADD COLUMN cron_expression VARCHAR(120),
    ADD COLUMN cron_zone VARCHAR(64);

-- The database refuses rows that mix the two schedules or have neither, so a bad write from any
-- instance fails loudly instead of producing a workflow the scheduler cannot advance.
ALTER TABLE workflows
    ADD CONSTRAINT chk_workflow_schedule CHECK (
        trigger_type <> 'CRON'
        OR (interval_seconds > 0 AND cron_expression IS NULL AND cron_zone IS NULL)
        OR (interval_seconds = 0 AND cron_expression IS NOT NULL AND cron_zone IS NOT NULL)
    );
