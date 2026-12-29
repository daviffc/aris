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

## 3. Scheduling in memory with a priority queue

**Decision:** CRON workflows (interval-based) are kept in a `PriorityBlockingQueue` ordered by `nextRunTime`. A single worker thread sleeps at most 500 ms, runs the due workflow and re-queues it with the next run time, which is persisted.

**Why:** simple, no extra infrastructure, and the next run time survives restarts because it is stored in `workflows.next_run_time` and reloaded at startup.

**Known limitation:** this only works with **one instance**. Two instances would both load the same workflows and run them twice. The usual fixes are:
- claim due rows in the database with `SELECT ... FOR UPDATE SKIP LOCKED`, so each run is taken by one instance only;
- or a lock library such as ShedLock;
- or an external scheduler (Quartz in clustered mode).

Scheduled runs also execute on the scheduler thread, so a slow workflow delays the next due one.

**Persisting the next run is best effort.** After each run the worker advances `nextRunTime` in memory, tries to save it and puts the workflow back in the queue even when the save fails (the failure is logged with the workflow id). The alternative, skipping the re-queue on a failed save, was the original behaviour and silently stopped the workflow until a restart. The cost: if the database stays down and the application restarts, the workflow resumes from the last saved `next_run_time`, which may be in the past, so it runs once right away. `WorkflowSchedullerTest.workflowStaysScheduled_whenSavingItsNextRunFails` covers it.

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
