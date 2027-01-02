# Design decisions

Short records of the choices that shape Aris, what was considered instead, and what each choice costs.

## 1. Spring JDBC instead of JPA/Hibernate

**Decision:** repositories are written with `JdbcTemplate` and explicit SQL.

**Why:**
- A workflow is an aggregate (workflow + ordered steps) that is always read and written as a whole. Explicit SQL makes the one query per aggregate visible and avoids lazy-loading surprises and N+1 queries.
- Step configuration is stored as `JSONB`. With JDBC it is a cast in one place; with JPA it needs a custom converter or a third-party type library.
- `save` is an upsert (`INSERT ... ON CONFLICT DO UPDATE`). JPA's `merge` semantics are harder to reason about for an aggregate whose identity is assigned by the domain, not by the database.
- Domain classes stay free of persistence annotations. `Workflow.restore(...)` and `Step.restore(...)` rebuild objects with validation instead of relying on reflection and no-arg constructors.

**Cost:** more code per repository, mapping written by hand, no dirty checking. A schema change means touching SQL and row mappers.

**When JPA would be the better choice:** many entities with simple CRUD and deep relationships, where the mapping boilerplate would dominate.

## 2. Bounded thread pool for manual executions

**Decision:** manual executions run on a `ThreadPoolExecutor` with 4 threads, a queue of 100 and `AbortPolicy`.

**Why:**
- An unbounded pool (`Executors.newCachedThreadPool`) lets a burst of API calls create one thread per request until the JVM runs out of memory.
- An unbounded queue hides overload: requests are accepted and wait forever.
- With a bounded queue and `AbortPolicy`, overload is explicit: the 105th concurrent request is rejected and the API can answer with an error instead of degrading silently.

**Cost:** the numbers are fixed in code, not configuration, and were not chosen from load testing. A rejected request is not retried by the server.

## 3. Scheduled runs claimed in PostgreSQL with `FOR UPDATE SKIP LOCKED`

**Decision:** the `workflows.next_run_time` column is the schedule; there is no in-memory queue. Every instance runs one polling thread (`WorkflowScheduller`) that, once per `aris.scheduler.poll-interval` (1 s), asks `JdbcRunClaimStore` for as many due runs as it has free slots. One transaction selects due CRON workflows with `FOR UPDATE SKIP LOCKED`, moves each one's `next_run_time` one interval past the database clock and inserts a `PENDING` execution with `owner_id` (the instance id) and `lease_expires_at`. The run then executes on the execution pool, never on the polling thread. While runs are in progress the same thread renews their leases every `heartbeat-interval` (10 s, lease 30 s).

**Why:**
- Exactly one instance claims a due slot. A row locked by one claiming transaction is skipped by the others instead of blocking them, and once that transaction commits the row is no longer due. `JdbcRunClaimStoreIntegrationTest.concurrentInstancesNeverClaimTheSameDueRunTwice` runs four concurrent claimers over 40 due workflows and expects 40 claims, 40 distinct workflows and 40 execution rows. `TwoInstanceSchedulingIntegrationTest` goes one level up: two complete schedulers (own instance id, polling thread, heartbeat and execution pool) share one database while 20 workflows fire every second for five seconds; both instances execute runs, no execution runs twice, every run finishes on its first attempt and two runs of one workflow are never less than 800 ms apart.
- Advancing the next run and inserting the execution in the same transaction removes the class of bug fixed in PR #16 (a run happened but its next run time was not saved): either both are written or neither is.
- Times come from `now()` in PostgreSQL, so instances whose clocks drift still agree on what is due.
- A semaphore with `max-concurrent-runs` permits (4) caps how many runs an instance claims; it never takes work it cannot start, so another instance can pick it up.
- No new infrastructure: the database already exists and is the source of truth.

**Rejected alternatives:**
- *ShedLock:* it guarantees that a job runs on one node at a time, but it locks a whole job, not one run of one workflow, and gives no per-run owner or lease to recover from.
- *Quartz in clustered mode:* solves the problem with 11 extra tables and its own threading model; too much to explain and operate for interval triggers.
- *A message broker (RabbitMQ, Kafka):* would need an outbox to stay consistent with the database and one more service to run. The webhook-gateway project uses that design where delivery volume justifies it.
- *Leader election (only one instance schedules):* simpler counting, but a dead leader stops all scheduling until a new one is elected, and the work is not spread.

**Costs and semantics:**
- An instance that was down for several intervals runs a workflow once when it comes back, not once per missed interval: the next run is computed from "now", not from the old next run time.
- Polling costs one small indexed query per instance per second even when nothing is due (`idx_workflows_next_run` is a partial index on enabled workflows).
- A run is claimed before it executes. If the instance dies after the claim, the execution stays `PENDING` or `RUNNING` until its lease expires, and then another instance takes it back (decision 8).
- Manual runs do not go through the claim store: they run on the instance that received the request, without owner or lease.

## 4. Retries per step, inside the same execution

**Decision:** retries happen inside `WorkflowExecutor`, per step, up to `max_retries`. Between attempts the executor waits an exponential backoff with jitter computed by `RetryBackoff`: retry *n* waits between half and all of `retry_backoff_millis * 2^(n-1)`, capped by `aris.executor.max-retry-backoff-millis` (5 minutes by default). Every attempt is written to `execution_logs` with its `attempt_number`, and a `RETRYING` line says how long the pause is.

**Why:** a failed step is retried without creating a new execution and without re-running the steps that already succeeded. The execution history shows exactly which attempt failed and why.

**Interruption:** when the application shuts down, the thread is interrupted and the executor stops retrying instead of sleeping through the backoff (`fix: stop workflow retries on interruption`). A retry never starts after shutdown began.

**Why exponential with jitter:** a receiver that is down or overloaded needs more room after each failure, and a constant pause keeps hitting it at the same rate. Without jitter, runs that failed at the same moment (one outage, many workflows) would retry at the same instant and fail together again. Aris uses "equal jitter" (half fixed, half random) instead of "full jitter" (random from zero): full jitter spreads the load a little better, but it can retry almost immediately, and a step configured with a 1 s backoff should never be retried after a few milliseconds. The base is still the `retryBackoffMillis` of the step, so existing workflows keep working; their first retry now waits between half the base and the base, and later retries wait longer.

**Rejected alternatives:**
- *Constant backoff (version 1):* simple, but it does not back off from a struggling receiver and synchronises retries.
- *Exponential without jitter:* backs off, but runs that failed together stay in lockstep.
- *A retry library (Spring Retry, Resilience4j):* one formula and an interruption-aware loop do not justify a dependency, and the loop here also writes the execution log of every attempt.

**Cost:** retries happen in memory: if the process dies mid-retry, a scheduled run is taken back after its lease expires and starts again from its first step (decision 8); a manual run stays `RUNNING`.

## 5. HTTP actions disabled by default, with SSRF protection

**Decision:** `HTTP_REQUEST` steps only run when `ARIS_HTTP_ACTIONS_ENABLED=true`, only to hosts in `ARIS_HTTP_ALLOWED_HOSTS`, and only when the host resolves to a public address.

**Why:** a workflow engine that makes HTTP calls from user input is a textbook SSRF vector: a step could target `169.254.169.254` (cloud metadata) or services on the internal network. Checking the resolved address, not only the host name, blocks DNS names that point to private ranges.

## 6. Flyway for the schema, a separate location for demo data

**Decision:** the schema lives in versioned migrations (`db/migration`). The demo workflow lives in a repeatable migration in `db/demo`, loaded only when `SPRING_FLYWAY_LOCATIONS` includes it (as `docker compose` does).

**Why:** demo data never reaches a real database by accident, and tests run against the plain schema. The seed uses fixed ids and `ON CONFLICT DO NOTHING`, so running it again is harmless.

## 7. Testcontainers instead of H2

**Decision:** integration tests run against a real PostgreSQL 16 container.

**Why:** the schema uses `JSONB`, `TIMESTAMPTZ`, partial indexes and `ON CONFLICT`. H2 emulates some of these partially and would let PostgreSQL-only bugs through.

**Cost:** tests need Docker and are slower to start (a few seconds per container).

## 8. Recovery of expired leases: at-least-once, fenced by the attempt number

**Decision:** before claiming new due runs, every poll calls `JdbcRunClaimStore.recoverExpiredRuns`. In one transaction it selects scheduled runs in `PENDING` or `RUNNING` whose `lease_expires_at` passed, with `FOR UPDATE SKIP LOCKED`:
- a run claimed fewer than `aris.scheduler.max-run-attempts` times (3) goes back to `PENDING` with the polling instance as owner, a new lease and `attempt + 1`; the instance runs it again from the first step, with a `lease-recovery` log line in front of its step logs;
- a run that already used every attempt is marked `FAILED`, released, and gets a `lease-recovery` log line saying why. This happens even when the instance has no free slot, so a run that kills every instance it lands on (a poison run) stops after three tries.

Every write about a claimed run is fenced: `startRun` and `completeRun` only update the row `WHERE owner_id = ? AND attempt = ?` and the run is still in progress. `attempt` is the fencing token. An instance that was paused longer than its lease (long GC pause, network partition from the database) and then finishes the run gets `false`, logs that the result was discarded and writes nothing, so it cannot overwrite the result of the instance that took over.

**Why:**
- A lease alone only tells who *should* own a run. Without the fence, the paused instance and the new owner would both write the final status and the last writer would win.
- Expired leases are checked with the database clock, like the claim, so clock drift between instances does not matter.
- `TwoInstanceSchedulingIntegrationTest` kills an instance in the middle of three runs (its polling thread and heartbeat stop while its steps are still blocked). The second instance takes all three back after the 2 s lease and finishes them (attempt 2); when the dead instance's steps finally return, its results are refused and the rows keep the second instance's result.
- Recovered runs use the same slots as new runs, so an instance never takes more work than `max-concurrent-runs`, and recovery comes first so an old run is not starved by new ones.

**Semantics: at-least-once, not exactly-once.** A step can run twice: the old owner may still be executing it when the new owner starts. Aris cannot undo an HTTP call, so `HTTP_REQUEST` steps send an `Idempotency-Key` header (`<execution id>:<step id>`). The key is the same for every retry of the step and for every attempt of the run, so a receiver that stores it can apply a `POST` once. `POST` was added to HTTP actions in this change (JSON or text body, at most 64 KiB) because idempotency only matters for calls with effects.

**Rejected alternatives:**
- *Resume from the last finished step:* needs a durable checkpoint after every step and steps that tolerate being cut in half. Restarting from the first step is simpler to reason about, and the idempotency key covers the repeated calls.
- *Mark every expired run as failed:* simple, but a crash would lose scheduled work, which is what the lease was for.
- *Fail interrupted runs at startup:* `datasync-engine` does that today (`failInterrupted`), and it also fails runs of other instances that are still alive. The lease says which runs are really orphaned.
- *Retry forever:* a run that crashes the process would cycle through every instance; the attempt limit stops it.

**Limits:**
- Manual runs have no owner and no lease, so a manual run whose instance dies stays `RUNNING`. Giving them a lease would require the API-only instances (scheduler disabled) to send heartbeats too.
- A run is detected as orphaned only after the lease expires (30 s by default) plus one poll.
- Step logs are written when a run completes, so an attempt that crashed leaves no step logs. The attempt that takes over records a `lease-recovery` line and then its own steps.

## 9. Cron expressions next to the interval schedule

**Decision:** a `CRON` trigger has exactly one schedule: `interval_seconds > 0`, or a `cron_expression` with a `cron_zone` and `interval_seconds = 0`. Expressions are parsed with Spring's `CronExpression` (six fields, second precision, macros such as `@daily`). `Trigger.nextRunAfter` is the only place that computes the next slot, and `JdbcRunClaimStore` calls it with the database clock (`now()` read in the claim query), so interval and cron workflows go through the same claim path. A `CHECK` constraint (`chk_workflow_schedule`, migration V4) rejects rows that mix both schedules or have neither.

**Why:**
- The interval API keeps working unchanged; existing rows are valid under the new constraint.
- Spring's parser is already on the classpath (`spring-context`), handles day-of-week ranges, `L`, `W`, `#` and daylight-saving changes through `ZonedDateTime`, and is the same syntax as `@Scheduled`.
- The zone is stored per workflow because "9:30 on weekdays" means a different instant in São Paulo and in UTC, and only the zone, not a fixed offset, follows daylight saving.
- Invalid expressions, unknown zones and expressions that never match (such as 30 February) fail at creation with `400`, never later inside the claim transaction.

**Rejected alternatives:**
- *cron-utils or Quartz cron:* more formats (Unix five-field, Quartz year field), but one more dependency for a feature Spring already ships.
- *Compute the next slot in SQL:* PostgreSQL has no cron parser; `pg_cron` schedules database jobs, not application rows.
- *Replay missed slots:* after a long outage a minutely workflow would run hundreds of times at once. The workflow runs once and then follows its schedule, the same rule as intervals.

**Limits:**
- Precision is the poll interval (1 s by default): a run starts up to one poll after its slot.
- Five-field Unix expressions (`30 9 * * 1-5`) are rejected with a message showing the six-field form instead of being guessed.

## 10. API keys with three roles instead of users and passwords

**Decision:** every endpoint except `GET /build-info` requires an `X-API-Key` header. `ARIS_API_KEYS` lists `name:ROLE:sha256-of-key` entries; `ApiKeyRegistry` hashes the presented key and compares it with every configured hash using `MessageDigest.isEqual`. Roles are `READER` (read workflows and executions), `OPERATOR` (also trigger executions) and `ADMIN` (also create workflows). `ApiRole.authorities()` gives each role the authorities of the roles below it, so a URL rule names only the lowest role. `SecurityConfig` ends with `anyRequest().denyAll()`.

**Why:**
- The callers are programs: scripts, CI jobs, the planned MCP server (`aris-mcp`) and a future dashboard. A header with a long random key is what they can send; a login form or an OAuth flow would add a server and screens that no caller needs.
- Only the hash is configured, so a leaked `.env`, a `docker inspect` or a log line does not give a working key. Keys are 32 random bytes, so a plain SHA-256 cannot be brute-forced; a slow password hash (bcrypt) would only cost time on every request.
- Creating a workflow is `ADMIN` because a workflow can make HTTP calls to allowlisted hosts; triggering an existing one is lower risk, so a CI job can hold an `OPERATOR` key without being able to define new calls.
- Deny by default: a new endpoint answers `403` until it is added to the rules, instead of being open by accident.
- A malformed entry stops the application at startup. Silently skipping it would lock a client out with no clue why.
- Errors use the same `{"error": "..."}` body as the rest of the API, so a client or an agent parses one shape.

**Rejected alternatives:**
- *HTTP Basic with users in the database:* passwords chosen by people are weak, and storing them needs bcrypt, user management endpoints and a migration, for callers that are not people.
- *JWT from an identity provider (Keycloak, Auth0):* the right choice when people log in or many services share identities; here it would add a server to run and token validation to explain, with no caller that needs it.
- *Method security (`@PreAuthorize` on each controller method):* keeps the rule next to the code, but the whole policy is six routes; one table in `SecurityConfig` is easier to review and to test.
- *`RoleHierarchy` bean:* Spring Security can expand roles itself, but an explicit list in `ApiRole` is visible in one place and has a unit test.

**Limits:**
- Keys do not expire and are rotated by editing `ARIS_API_KEYS` and restarting; to rotate without downtime, add the new key, move the client, then remove the old one.
- There is no per-key rate limit; Aris is meant to sit behind a private network or a gateway that limits traffic.
- The key name is not yet written to the logs or to the execution record, so the audit trail does not show who triggered a run.

## 11. Observability with Micrometer observations, Actuator and OTLP

**Decision:** `WorkflowExecutor` wraps each execution and each step in a Micrometer `Observation` (`aris.execution`, `aris.step`). Spring Boot Actuator turns every observation into a timer and, through `micrometer-tracing-bridge-otel`, into an OpenTelemetry span. Metrics are served in Prometheus format at `/actuator/prometheus` (`READER` key); spans go over OTLP when `MANAGEMENT_OTLP_TRACING_ENDPOINT` is set. `/actuator/health` and its liveness and readiness groups are public and show statuses without details. HTTP actions write the `traceparent` header of the step span through `TraceHeaders`.

**Why:**
- One instrumentation point gives both signals: the timer and the span of a step start and stop together, with the same tags, so a slow step in a dashboard has a trace with the same name.
- Tags are low-cardinality on purpose (`outcome`, `action`). Workflow, execution and step ids go to the span only; as metric tags they would create one time series per execution and grow Prometheus memory without bound. A unit test checks that.
- A scheduler's failures are mostly silent: a step that keeps retrying, a run that takes longer every day. `aris_step_retry_total` and the duration histograms make those visible without reading logs.
- Several instances share the work (decision 3), so one execution can be claimed, recovered and retried on different machines. A trace id in every log line, plus the execution id in the MDC, is how one run is followed across them.
- Health is public because load balancers and container probes do not send keys, but it shows no details: the database URL or disk paths would help an attacker more than an operator. Every other actuator endpoint stays closed (`denyAll`), and only `health` and `prometheus` are exposed at all.
- OTLP is the vendor-neutral protocol: the same configuration works with an OpenTelemetry Collector, Jaeger, Grafana Tempo or a hosted backend.

**Rejected alternatives:**
- *Separate `MeterRegistry` counters and a manual tracer:* two APIs to keep in sync at every point, for the same information.
- *OpenTelemetry Java agent:* instruments more libraries with no code, but it is a second JVM argument to ship, hides what is measured, and the step-level spans would still need code.
- *Workflow id as a metric tag:* per-workflow dashboards would be convenient, but the number of workflows is unbounded. Per-workflow analysis belongs in traces or in the `executions` table.
- *Management endpoints on a separate port:* common in Kubernetes, but it adds a second port to the Docker setup and the README; one port with role checks covers the same need here.
- *Zipkin exporter:* simpler to run locally, but tied to one backend.

**Limits:**
- No Prometheus, Grafana or collector is bundled; the endpoints are ready, the stack around them is not.
- Spans of the polling loop itself (claim, renew, recover) are not recorded; only executions, steps and API requests are. A slow claim query shows in the HikariCP and JDBC metrics, not in a trace.
- With sampling at `1.0` every execution is traced; a busy installation should lower `ARIS_TRACING_SAMPLING_PROBABILITY`.
