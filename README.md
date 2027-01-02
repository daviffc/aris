
# Aris — Workflow Automation Engine

[![Aris CI](https://github.com/daviffc/aris/actions/workflows/ci.yml/badge.svg)](https://github.com/daviffc/aris/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-21-blue)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.5-green)
![License](https://img.shields.io/badge/License-MIT-lightgrey)

Aris is a backend workflow automation engine built with Java 21 and Spring Boot. It supports scheduled and manually triggered workflows, ordered execution steps, retry policies, and persistent execution history.

The project focuses on backend engineering concepts including execution lifecycle management, relational persistence, asynchronous processing, automated testing, and containerized delivery.

## Quickstart

Requires only Docker.

```bash
git clone https://github.com/daviffc/aris.git
cd aris
docker compose up --build
```

The stack starts PostgreSQL and the API on `http://127.0.0.1:8080`, and seeds a demo workflow called `demo-hello`.

The demo stack accepts three local-only API keys, one per role (see [Authentication](#authentication)):

```bash
READER=demo-reader
OPERATOR=demo-operator

# list workflows
curl -s -H "X-API-Key: $READER" http://127.0.0.1:8080/workflows

# trigger the demo workflow
curl -s -X POST -H "X-API-Key: $OPERATOR" \
  http://127.0.0.1:8080/workflows/00000000-0000-4000-8000-000000000001/executions

# follow the execution, including the log of every step attempt
curl -s -H "X-API-Key: $READER" http://127.0.0.1:8080/executions/<execution-id>
```

Why the engine is built the way it is: [docs/decisions.md](docs/decisions.md).

## Features

- REST API for creating and retrieving workflows
- API key authentication with reader, operator and admin roles; routes not listed are denied
- Manual triggers, fixed-interval schedules and cron expressions with a time zone
- Ordered workflow steps
- Retries per step with exponential backoff and jitter (capped)
- Execution states and step-level logs
- PostgreSQL persistence using Spring JDBC
- Versioned database migrations with Flyway
- Asynchronous manual execution with a bounded thread pool
- Unit and integration tests with JUnit 5 and Testcontainers
- Docker-based application packaging
- GitHub Actions CI and container publishing
- Isolated local staging environment
- Staging image verification by SHA-256 digest
- Automated local staging update checks and smoke tests

## Technology Stack

| Area | Technologies |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot 3.5 |
| API | Spring Web, Bean Validation, Spring Security (API keys) |
| Persistence | Spring JDBC, PostgreSQL 16 |
| Migrations | Flyway |
| Testing | JUnit 5, Spring Boot Test, Testcontainers |
| Build | Apache Maven |
| Containers | Docker, Docker Compose |
| CI/CD | GitHub Actions, GitHub Container Registry |
| Local deployment | PowerShell, Windows Task Scheduler |

## Architecture

Aris follows a layered backend architecture:

```text
                    REST API
                       |
                       v
                WorkflowService
                       |
          +------------+------------+
          |                         |
          v                         v
  WorkflowScheduller  ---->  WorkflowExecutor
  (claims due runs          (on the execution pool)
   from PostgreSQL)                 |
          |                         v
          |                  Action Executors
          |                  LOG_MESSAGE
          |                  HTTP_REQUEST
          |
          v
    Repository Interfaces
          |
          v
     JDBC Repositories
          |
          v
       PostgreSQL
```

The application separates workflow definitions, execution logic, persistence, and HTTP endpoints.

See [Architecture Documentation](docs/architecture.md) for additional details.

## Execution Model

A workflow contains an ordered list of steps and a trigger.

Supported triggers:

- `MANUAL`: execution is requested through the REST API.
- `CRON`: scheduled execution, with exactly one of:
  - `intervalSeconds`: runs every *n* seconds;
  - `cronExpression`: a six-field Spring cron expression (`second minute hour day-of-month month day-of-week`, macros such as `@daily` accepted), evaluated in `cronZone` (IANA zone, default `UTC`).

```json
{
  "name": "weekday-report",
  "triggerType": "CRON",
  "cronExpression": "0 30 9 * * MON-FRI",
  "cronZone": "America/Sao_Paulo",
  "steps": [{ "name": "log", "actionType": "LOG_MESSAGE", "config": { "message": "report" } }]
}
```

Slots missed while no instance was running are not replayed: the workflow runs once and then follows its schedule. See [decision 9](docs/decisions.md#9-cron-expressions-next-to-the-interval-schedule).

Supported action types:

- `LOG_MESSAGE`: writes a configured message.
- `HTTP_REQUEST`: executes a restricted `GET`, `HEAD` or `POST` (JSON or text body up to 64 KiB) when explicitly enabled.

HTTP actions are disabled by default.

Each execution has a lifecycle that includes states such as:

```text
PENDING -> RUNNING -> SUCCEEDED
                  \-> FAILED
```

Step execution supports retries and records the outcome of each attempt. Retry *n* of a step waits between half and all of `retryBackoffMillis * 2^(n-1)`, capped by `aris.executor.max-retry-backoff-millis` (5 minutes); see [decision 4](docs/decisions.md#4-retries-per-step-inside-the-same-execution).

Scheduled runs are claimed in PostgreSQL by one instance with a lease that it renews while the run is in progress. If that instance dies, another one takes the run back when the lease expires and runs it again from the first step, up to `aris.scheduler.max-run-attempts` (3) times, and then marks it `FAILED`. Delivery is at-least-once: HTTP actions send an `Idempotency-Key` header (`<execution id>:<step id>`) so the receiver can ignore repeats. See [decision 8](docs/decisions.md#8-recovery-of-expired-leases-at-least-once-fenced-by-the-attempt-number).

## Authentication

Every endpoint except `GET /build-info` and the health checks requires an API key in the `X-API-Key` header. Each key has one role, and each role includes the ones below it:

| Route | Lowest role |
|---|---|
| `GET /build-info` | public |
| `GET /actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` | public (statuses only, no details) |
| `GET /actuator/prometheus` | `READER` |
| `GET /workflows`, `GET /workflows/{id}`, `GET /executions/{id}` | `READER` |
| `POST /workflows/{id}/executions` | `OPERATOR` |
| `POST /workflows` (a workflow can call external hosts) | `ADMIN` |
| anything else | denied |

A missing or unknown key gets `401`; a key whose role is too low gets `403`. Both return `{"error": "..."}`.

Keys are configured with `ARIS_API_KEYS`, as comma-separated `name:ROLE:sha256-of-key` entries. Only the SHA-256 of each key is stored, so the environment never holds a usable key:

```bash
KEY="$(openssl rand -hex 32)"           # give this to the client
printf %s "$KEY" | sha256sum            # put this hash in ARIS_API_KEYS
# ARIS_API_KEYS=ci-bot:OPERATOR:<hash>,dashboard:READER:<hash>
```

In PowerShell: `$k = -join ((1..32) | % { '{0:x2}' -f (Get-Random -Max 256) })`, then `(Get-FileHash -Algorithm SHA256 -InputStream ([IO.MemoryStream]::new([Text.Encoding]::UTF8.GetBytes($k)))).Hash.ToLower()`.

A malformed entry stops the application at startup. With no keys configured, every protected route answers `401`. The Docker Compose demo ships keys `demo-reader`, `demo-operator` and `demo-admin`; they are for a local machine only. See [decision 10](docs/decisions.md#10-api-keys-with-three-roles-instead-of-users-and-passwords).

## Observability

- **Health:** `GET /actuator/health` reports `UP` or `DOWN` with the status of each component (`db`, `diskSpace`) and no details. `/actuator/health/liveness` and `/actuator/health/readiness` are the container probes; readiness includes the database.
- **Metrics:** `GET /actuator/prometheus` (needs a `READER` key) serves Micrometer metrics in Prometheus format: JVM, HTTP server, connection pool, and the Aris ones below. Every series has the tag `application="aris"`.

  | Metric | Tags | Meaning |
  |---|---|---|
  | `aris_execution_seconds` | `outcome` (`succeeded`, `failed`, `cancelled`) | duration of each execution |
  | `aris_step_seconds` | `action`, `outcome` | duration of each step, retries included |
  | `aris_step_retry_total` | `action` | retries scheduled after a failed attempt |

  Prometheus 3 sends the key with `http_headers: { X-API-Key: { secrets: [<reader key>] } }` in the scrape config.
- **Traces:** each execution is an OpenTelemetry span with one child span per step, carrying the workflow, execution and step ids. HTTP requests to the API get their own spans, and HTTP actions send the W3C `traceparent` header so the receiver can continue the trace. Spans are exported over OTLP when `MANAGEMENT_OTLP_TRACING_ENDPOINT` is set (for example `http://localhost:4318/v1/traces` for an OpenTelemetry Collector or Jaeger); `ARIS_TRACING_SAMPLING_PROBABILITY` (default `1.0`) sets the sampled fraction.
- **Logs:** with tracing on, every line written inside a span carries its trace and span ids, and lines written during an execution also carry the workflow and execution ids, so a log line leads to its trace and back.

See [decision 11](docs/decisions.md#11-observability-with-micrometer-observations-actuator-and-otlp).

## Requirements

- Java 21
- Apache Maven
- Docker Desktop or Docker Engine with Docker Compose
- Git

## Running Locally

### 1. Clone the repository

```bash
git clone https://github.com/daviffc/aris.git
cd aris
```

### 2. Configure PostgreSQL

Copy the example environment file:

```bash
cp .env.example .env
```

Edit `.env` and replace `change_me` with a strong development password.

Use a password without shell-special characters for the simplest local setup.

Do not commit `.env`.

### 3. Start PostgreSQL

```bash
docker compose up -d
docker compose ps
```

The PostgreSQL development instance listens on port `5455` on localhost.

### 4. Configure the application environment

In Git Bash:

```bash
export DB_USER=aris
export DB_PASSWORD="$(sed -n 's/^DB_PASSWORD=//p' .env | tr -d '\r')"
export DB_URL="jdbc:postgresql://127.0.0.1:5455/aris"
```

### 5. Run the application

```bash
mvn spring-boot:run
```

Spring Boot starts on:

```text
http://127.0.0.1:8080
```

Flyway automatically applies the database migrations during startup.

## API Examples

The examples read the key from `ARIS_KEY`. Creating a workflow needs an `ADMIN` key, triggering one an `OPERATOR` key, and reading a `READER` key.

```bash
export ARIS_KEY=demo-admin   # local demo key; use your own outside the demo
```

### Create a workflow

```bash
curl -i -X POST http://127.0.0.1:8080/workflows \
  -H "X-API-Key: $ARIS_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "name": "Example workflow",
    "description": "A simple manual workflow",
    "triggerType": "MANUAL",
    "steps": [
      {
        "name": "Write a message",
        "actionType": "LOG_MESSAGE",
        "config": {
          "message": "Hello from Aris"
        },
        "maxRetries": 0,
        "retryBackoffMillis": 0
      }
    ]
  }'
```

The response contains the workflow ID.

### List workflows

```bash
curl -H "X-API-Key: $ARIS_KEY" http://127.0.0.1:8080/workflows
```

### Retrieve a workflow

```bash
curl -H "X-API-Key: $ARIS_KEY" http://127.0.0.1:8080/workflows/WORKFLOW_ID
```

### Trigger a manual execution

```bash
curl -i -X POST -H "X-API-Key: $ARIS_KEY" \
  http://127.0.0.1:8080/workflows/WORKFLOW_ID/executions
```

The API returns HTTP 202 with the execution ID.

### Retrieve an execution

```bash
curl -H "X-API-Key: $ARIS_KEY" http://127.0.0.1:8080/executions/EXECUTION_ID
```

### Identify the deployed version

```bash
curl http://127.0.0.1:8080/build-info
```

The build information endpoint exposes the application name and the Git commit embedded during the Docker image build. It needs no key, so deployment smoke tests use it.

## Automated Testing

Run all tests with:

```bash
mvn clean verify
```

The test suite covers domain restoration, workflow execution, retry behavior, scheduler behavior, PostgreSQL persistence, execution history, and selected security and capacity controls.

`TwoInstanceSchedulingIntegrationTest` runs two schedulers against one PostgreSQL database: on the normal path no scheduled run executes twice, and when one instance dies in the middle of its runs the other finishes every one of them.

PostgreSQL integration tests use Testcontainers and require Docker.

## CI/CD

GitHub Actions runs Maven verification for pushes and pull requests.

After successful verification, pushes to the configured publishing branches can build and publish Docker images to GitHub Container Registry.

The published images include immutable commit-specific tags.

The local staging environment uses:

- A separate PostgreSQL instance and Docker volume
- An isolated Docker Compose project
- A published GHCR image
- A localhost-only API port
- Post-deployment smoke tests

A PowerShell script checks the staging image digest and can update the local container when a new image is available.

The local scheduled deployment process runs only while the host computer and Docker Desktop are available.

Production cloud deployment is not implemented.

## Security and Limitations

Aris is a personal engineering and learning project. It is not a production-ready multi-tenant workflow platform.

Current limitations include:

- API keys do not expire and have no per-key rate limit (see [decision 10](docs/decisions.md#10-api-keys-with-three-roles-instead-of-users-and-passwords))
- Intended for a private network, not the public internet
- HTTP actions disabled by default
- HTTP action allowlisting is not a complete SSRF defense
- Scheduled runs are at-least-once: a run whose instance dies is executed again from its first step, so receivers of HTTP actions should honour the `Idempotency-Key` header
- Manual runs are not recovered: if their instance dies, they stay `RUNNING`
- Cron expressions have second precision but runs start on the next poll (1 s by default), and missed slots are not replayed
- No production cloud infrastructure; metrics and traces are exposed, but no Prometheus, Grafana or collector is bundled

Do not expose the REST API directly to the public internet.

See [Security Policy](SECURITY.md).

## Repository Structure

```text
.github/workflows/          CI and image publishing
scripts/                    Local staging operations
src/main/java/
  actions/                  Action implementations
  api/                      REST endpoints and DTOs
  bootstrap/                Startup initialization
  config/                   Execution pool configuration
  domain/                   Domain models and enums
  engine/                   Workflow scheduling and execution
  repository/               Repository interfaces and JDBC implementations
  service/                  Application services
src/main/resources/
  db/migration/             Flyway migrations
src/test/java/              Unit and integration tests
compose.staging.yml         Isolated local staging
docker-compose.yaml         Development PostgreSQL
Dockerfile                  Multi-stage container build
```

## License

This project is licensed under the MIT License. See [LICENSE](LICENSE).
