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
- Exactly one instance claims a due slot. A row locked by one claiming transaction is skipped by the others instead of blocking them, and once that transaction commits the row is no longer due. `JdbcRunClaimStoreIntegrationTest.concurrentInstancesNeverClaimTheSameDueRunTwice` runs four concurrent claimers over 40 due workflows and expects 40 claims, 40 distinct workflows and 40 execution rows.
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
- A run is claimed before it executes. If the instance dies after the claim, the execution stays `PENDING` or `RUNNING` with an expired lease. Taking those runs back (at-least-once) is the next roadmap item; until then they are visible in the API but not retried.
- Manual runs do not go through the claim store: they run on the instance that received the request, without owner or lease.

## 4. Retries per step, inside the same execution

**Decision:** retries happen inside `WorkflowExecutor`, per step, up to `max_retries`, sleeping `retry_backoff_millis` between attempts. Every attempt is written to `execution_logs` with its `attempt_number`.

**Why:** a failed step is retried without creating a new execution and without re-running the steps that already succeeded. The execution history shows exactly which attempt failed and why.

**Interruption:** when the application shuts down, the thread is interrupted and the executor stops retrying instead of sleeping through the backoff (`fix: stop workflow retries on interruption`). A retry never starts after shutdown began.

**Cost:** the backoff is constant, not exponential, and there is no jitter. Retries happen in memory: if the process dies mid-retry, the execution stays `RUNNING` and is not resumed.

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
