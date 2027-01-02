# Roadmap

Progress tracker for Aris version 2. Each item lands on `main` through a pull request with the
`Build and Integration Tests` check green. Items are checked off as they are merged.

## Version 1 (done)
- [x] Workflows with ordered steps, retries per step and execution logs
- [x] Interval scheduling, manual trigger, bounded execution pool
- [x] PostgreSQL persistence with Flyway, Testcontainers integration tests
- [x] HTTP actions disabled by default, with host allowlist and SSRF protection
- [x] One-command demo (Docker Compose + seed), `docs/decisions.md`, Dependabot

## Version 2
- [x] Scheduler keeps a workflow queued when saving its next run fails (regression test), and logs
      through SLF4J with the workflow and execution ids in the MDC
- [x] Several instances: claim due runs in PostgreSQL with `FOR UPDATE SKIP LOCKED`, lease and
      heartbeat; scheduled runs execute off the scheduler thread
- [x] Recovery: runs stuck in `RUNNING` are retried or failed when the lease expires (at-least-once,
      documented), idempotency key on HTTP actions
- [x] Exponential backoff with jitter and real cron expressions, keeping the interval trigger
- [x] Spring Security with read, operate and admin roles, with access-denied tests
- [x] Micrometer, Actuator health checks and OpenTelemetry tracing
- [x] Integration test with two instances: no scheduled run executes twice on the normal path, and
      losing one instance does not lose a run
- [x] Rename the `taskScheduller` package and `WorkflowScheduller` class to the correct spelling
      (refactor only; the published container image keeps its old name so existing pulls keep working)
- [ ] Load measurement script with real results
- [ ] `docs/SYSTEM-DESIGN.pt-BR.md`
