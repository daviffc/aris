
# Aris — Architecture

## Overview

Aris is a single-instance workflow automation backend built with Java 21 and Spring Boot.

Its architecture separates HTTP request handling, application services, workflow execution, domain models, and relational persistence.

## Main Components

### REST API

`WorkflowController` exposes workflow creation and retrieval.

`ExecutionController` allows manual execution requests and execution status retrieval.

Request DTOs use Jakarta Bean Validation for input constraints.

### Security

Requests pass through Spring Security before reaching a controller. `ApiKeyAuthenticationFilter` reads the `X-API-Key` header and asks `ApiKeyRegistry` for the owner of the key; the registry compares the SHA-256 of the presented key with every configured hash in constant time. A known key marks the request as authenticated with the key's role (`ApiRole`: `READER`, `OPERATOR`, `ADMIN`, each including the lower ones). `SecurityConfig` maps every route to the lowest role it needs and denies any route it does not list. `JsonSecurityErrorHandler` answers `401` (no valid key) and `403` (role too low) with the same `{"error": "..."}` body as `ApiExceptionHandler`. Sessions are stateless and no cookie is issued.

### Application Service

`WorkflowService` coordinates workflow creation, persistence and manual execution submission. Saving a CRON workflow is enough to schedule it.

Manual executions use an asynchronous execution pool.

The pool has four worker threads and a bounded waiting queue.

### Workflow Scheduler

`WorkflowScheduller` has no in-memory queue. The `workflows.next_run_time` column is the schedule.

One polling thread per instance asks `JdbcRunClaimStore` for due runs, up to the number of free slots (`aris.scheduler.max-concurrent-runs`).

The claim is one transaction: `SELECT ... FOR UPDATE SKIP LOCKED` on due CRON workflows, `next_run_time` moved to the trigger's next slot after the database clock (one interval later, or the next match of its cron expression in its zone), and a `PENDING` execution inserted with the instance id as `owner_id` and a `lease_expires_at`.

Claimed runs execute on the shared execution pool, not on the polling thread. The polling thread renews the leases of its in-progress runs on every heartbeat.

Several instances can share one database: each due slot is claimed by exactly one of them.

Before claiming new runs, each poll takes back scheduled runs whose lease expired (`recoverExpiredRuns`): they go back to `PENDING` under the polling instance with `attempt + 1`, or are marked `FAILED` after `aris.scheduler.max-run-attempts`. Starting and completing a run are fenced by `owner_id` and `attempt`, so an instance that lost its lease cannot overwrite the result of the new owner.

A `CRON` trigger holds either an interval or a cron expression with a zone, never both; the `chk_workflow_schedule` constraint enforces the same rule in the database.

### Workflow Executor

`WorkflowExecutor` processes workflow steps in order.

Each step can define:

- Action type
- Configuration
- Maximum retry count
- Retry backoff (base of an exponential backoff with jitter, see `RetryBackoff`)

A failing step can cause subsequent steps to be skipped.

Execution logs record the outcome of each attempt.

### Action Executors

Actions implement the `ActionExecutor` interface.

Current implementations:

- `LogMessageExecutor`
- `HttpRequestExecutor`

HTTP actions are disabled by default and require explicit trusted-host configuration.

### Persistence

The application uses repository interfaces with Spring JDBC implementations.

PostgreSQL stores:

- Workflows
- Workflow steps
- Executions
- Execution logs

Flyway manages the relational schema.

Repository operations use transactions where applicable.

## CI/CD Architecture

```mermaid
flowchart TD
    A[Git Push or Pull Request] --> B[GitHub Actions]
    B --> C[Maven Verification]
    C --> D{Tests Passed?}
    D -->|No| E[Pipeline Failed]
    D -->|Yes, publishing branch push| F[Docker Build]
    F --> G[GitHub Container Registry]
    G --> H[Local Scheduled Image Check]
    H --> I{New Digest?}
    I -->|No| J[Keep Running Version]
    I -->|Yes| K[Docker Compose Update]
    K --> L[Smoke Test]
    L --> M{Healthy?}
    M -->|Yes| N[Deployment Complete]
    M -->|No| O[Attempt Previous Image Restoration]
```

The local staging updater is pull-based and checks the published image digest.

Rollback is limited to attempting to restore the previous application image. Database migrations are not automatically reversed.

## Data Consistency

JDBC repositories use transactional operations for persistence.

This does not guarantee exactly-once processing of external actions.

A failed or interrupted process may leave an execution in an intermediate persisted state.

Scheduled runs carry an owner and a lease, but expired leases are not recovered yet, and there is no transactional outbox.

## Scalability Constraints

Several instances can share the database; due runs are claimed with `FOR UPDATE SKIP LOCKED`.

A run whose instance dies after the claim keeps an expired lease and is not retried yet.

Manual and scheduled runs share the same bounded execution pool.

## Future Engineering Improvements

- API authentication and authorization
- Stronger SSRF prevention and network egress restrictions
- Recovery policy for interrupted executions
- Idempotency keys and duplicate-execution prevention
- Distributed scheduler coordination
- Metrics and observability
- Production deployment and operational monitoring
