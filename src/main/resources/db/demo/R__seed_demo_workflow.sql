INSERT INTO workflows (id, name, description, enabled, trigger_type, interval_seconds, next_run_time, created_at)
VALUES ('00000000-0000-4000-8000-000000000001', 'demo-hello', 'Demo workflow seeded for docker compose', TRUE, 'MANUAL', 0, NULL, now())
ON CONFLICT (id) DO NOTHING;

INSERT INTO workflow_steps (id, workflow_id, name, step_order, action_type, config, max_retries, retry_backoff_millis)
VALUES
    ('00000000-0000-4000-8000-000000000011', '00000000-0000-4000-8000-000000000001', 'greet', 1, 'LOG_MESSAGE', '{"message": "Hello from Aris"}', 0, 0),
    ('00000000-0000-4000-8000-000000000012', '00000000-0000-4000-8000-000000000001', 'finish', 2, 'LOG_MESSAGE', '{"message": "Demo workflow finished"}', 2, 500)
ON CONFLICT (id) DO NOTHING;
