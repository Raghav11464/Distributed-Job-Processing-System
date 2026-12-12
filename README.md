# Distributed Task Processing Platform

A **fault-tolerant, event-driven distributed task processing system** built with **Java 21, Spring Boot, RabbitMQ, MySQL, Spring Data JPA, and Docker Compose**.

This project demonstrates how production backend systems decouple client requests from heavy or failure-prone background work using a **two-service architecture**, the **Transactional Outbox Pattern**, **idempotent consumers**, **TTL-based delayed retries**, and a **Dead Letter Queue (DLQ)**—complete with a lightweight single-page Web Console for live monitoring.

---

## System Architecture

![Architecture Diagram](./docs/architecture.png)

```mermaid
flowchart LR
    Client["Client / Web Console :8080"] -->|"REST HTTP"| API["API Service :8080"]
    API -->|"Save Task and Outbox"| DB[("MySQL 8 :3307")]
    API -->|"Outbox Poller 5s to task_queue"| MQ["RabbitMQ :5672 / :15672"]
    MQ -->|"Consume task_queue and task_dlq"| Worker["Worker Service :8081"]
    Worker -->|"Update Status and Logs"| DB
```

### Components

| Component | Port | Responsibility |
|---|---|---|
| **API Service** (`api-service`) | `8080` | Exposes REST APIs, validates requests, persists tasks + outbox events atomically in MySQL, polls outbox every 5s to publish to RabbitMQ, and serves the single-page Web Console (`/`). |
| **Worker Service** (`worker-service`) | `8081` | Listens to `task_queue` and `task_dlq`, enforces DB-level idempotency, executes tasks asynchronously via `TaskProcessorFactory`, records execution attempts, and manages retries / DLQ routing. |
| **MySQL 8** (`task_platform_mysql`) | `3307` (host) → `3306` | Stores `tasks`, `task_outbox`, and `task_execution_logs` in the `task_platform` database. |
| **RabbitMQ** (`task_platform_rabbitmq`) | `5672` (AMQP), `15672` (UI) | Decouples services via `task_queue`, `task_retry_queue` (5s TTL), `task_dlx` exchange, and `task_dlq`. |

---

## End-to-End Backend Pipeline & Workflow

### 1. Task Submission & Outbox Publishing (`api-service`)
1. Client sends `POST /tasks` (via the Web Console at `http://localhost:8080/`, `curl`, or Postman).
2. `TaskController` validates the DTO (`@Valid CreateTaskRequest`) and calls `TaskServiceImpl.createtask()`.
3. Inside a single `@Transactional` boundary:
   - Saves a new row in `tasks` with `status = PENDING` and `retryCount = 0`.
   - Saves a corresponding event in `task_outbox` with `status = PENDING`.
4. `API Service` immediately returns `201 Created` to the client without waiting for task execution.
5. `OutboxPublisherImpl` (`@Scheduled(fixedDelay = 5000)`) polls `task_outbox` for `PENDING` events, publishes `taskId` to `task_queue` via `TaskProducer`, and marks the outbox row as `SENT`. If RabbitMQ is temporarily down, the outbox row remains `PENDING` and is retried on the next poll.

### 2. Asynchronous Processing, Retries & DLQ (`worker-service`)

```mermaid
flowchart TD
    A["Client: POST /tasks"] --> B["API Service - Transactional"]
    B --> C["MySQL: Save tasks PENDING and task_outbox PENDING"]
    C --> D["OutboxPublisherImpl - Scheduled 5s"]
    D -->|"Publish taskId and mark SENT"| Q["RabbitMQ: task_queue"]
    Q --> W["Worker: TaskConsumer"]
    W --> IDEM{"Atomic DB Update: PENDING to PROCESSING"}
    IDEM -->|"0 rows updated"| SKIP["Skip Duplicate Message"]
    IDEM -->|"1 row updated"| EXEC["TaskProcessorFactory to EmailTaskProcessor"]
    EXEC -->|"Success"| DONE["MySQL: status COMPLETED and Log COMPLETED"]
    EXEC -->|"Exception"| FAIL["Log FAILED and Increment retryCount"]
    FAIL --> RETRY{"retryCount less than 3?"}
    RETRY -->|"Yes"| RQ["Reset PENDING to task_retry_queue 5s TTL"]
    RQ -->|"TTL Expires - Dead-Letter"| Q
    RETRY -->|"No"| DLX["MySQL: status FAILED and AmqpRejectAndDontRequeueException"]
    DLX --> DLQ["task_dlx to task_dlq to DeadLetterConsumer"]
```

### 3. Request-to-Execution Sequence

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant A as API Service
    participant DB as MySQL
    participant O as Outbox Poller
    participant R as RabbitMQ
    participant W as Worker Service

    C->>A: POST /tasks - EMAIL and payload
    A->>DB: Save Task PENDING and TaskOutbox PENDING
    A-->>C: 201 Created - returns task id
    loop Every 5 seconds
        O->>DB: Fetch PENDING outbox events
        O->>R: Publish taskId to task_queue
        O->>DB: Mark outbox event SENT
    end
    R->>W: Deliver taskId from task_queue
    W->>DB: Atomic UPDATE status = PROCESSING
    W->>DB: Insert STARTED row in task_execution_logs
    alt Processing Succeeds
        W->>DB: Update Task = COMPLETED and Log = COMPLETED
    else Processing Fails and retryCount less than 3
        W->>DB: Log = FAILED, retryCount++, Task = PENDING
        W->>R: Send taskId to task_retry_queue with 5s TTL
        Note over R: After 5s TTL, RabbitMQ routes back to task_queue
    else Retries Exhausted - retryCount reached 3
        W->>DB: Update Task = FAILED
        W--xR: Reject message to task_dlx and task_dlq
        R->>W: DeadLetterConsumer logs DLQ event
    end
```

### 4. Task Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> PENDING: POST /tasks
    PENDING --> PROCESSING: Worker atomic claim
    PROCESSING --> COMPLETED: Execution succeeds
    PROCESSING --> PENDING: Retryable failure with 5s TTL
    PROCESSING --> FAILED: Retries exhausted - routed to DLQ
    COMPLETED --> [*]
    FAILED --> [*]
```

1. **Idempotency Check:** `TaskConsumer` consumes `taskId` from `task_queue` and runs an atomic conditional SQL update (`markAsProcessingIfPending`):
   `UPDATE Task t SET t.status = :processing WHERE t.id = :id AND t.status = :pending`
   If `0` rows are updated, another worker already claimed or processed the task, so the message is safely skipped.
2. **Execution & Audit Log:** `TaskExecutionLogServiceImpl` creates a `STARTED` row in `task_execution_logs`, then `TaskProcessorFactory` dispatches to the matching processor (e.g., `EmailTaskProcessor`).
3. **Happy Path:** On success, `tasks.status` becomes `COMPLETED`, `processedAt` is recorded, and the log row is marked `COMPLETED`.
4. **Failure & Delayed Retry Path:**
   - The execution log records `FAILED` with the error message, and `retryCount` increments.
   - If `retryCount < 3`, status resets to `PENDING` and `taskId` is published to `task_retry_queue` (`x-message-ttl = 5000` ms). Once the 5s TTL expires, RabbitMQ's dead-letter routing automatically forwards the message back to `task_queue` without blocking any worker thread.
5. **Dead Letter Queue (DLQ):**
   - On the 3rd failure (`retryCount >= 3`), `tasks.status` is updated to `FAILED` and `TaskConsumer` throws `AmqpRejectAndDontRequeueException` (paired with `default-requeue-rejected=false`).
   - RabbitMQ routes the rejected message via `task_dlx` into `task_dlq`, where `DeadLetterConsumer` logs the permanently failed task for alerting/inspection.

---

## Key Backend Concepts Demonstrated

- **Two-Service Event-Driven Architecture:** Clean separation between ingestion (`api-service`) and asynchronous execution (`worker-service`).
- **Transactional Outbox Pattern:** Eliminates the dual-write problem between MySQL and RabbitMQ—either both task and outbox record commit, or neither does.
- **Database-Level Idempotency:** Optimistic atomic `UPDATE ... WHERE status = 'PENDING'` prevents duplicate processing under concurrent workers or message redeliveries.
- **Non-Blocking Delayed Retries (RabbitMQ TTL + DLX):** Uses broker-level message expiration (`5000ms`) instead of `Thread.sleep` inside listeners.
- **Dead Letter Queue (DLQ) Handling:** Prevents poison messages from looping infinitely by isolating exhausted tasks into `task_dlq`.
- **Execution Audit Trail:** Every attempt (`attempt`, `startedAt`, `finishedAt`, `status`, `errorMessage`) is persisted in `task_execution_logs`.
- **Factory / Strategy Pattern:** `TaskProcessorFactory` decouples message consumption from task-type execution logic (`TaskProcessor`), making new task types easy to plug in.
- **REST Best Practices:** Pagination (`Page<Task>`), status filtering, DTO validation (`@Valid`), and centralized exception handling (`@ControllerAdvice`).

---

## Dashboard & Observability Screenshots

### 1. Single-Page Web Console (`http://localhost:8080/`)
Live console served directly by `api-service` showing the 2-service flow, task submission, failure simulation, auto-refreshing status updates, filtering, and pagination:
![Web Console Dashboard](./docs/screenshots/dashboard-ui.jpg)

### 2. RabbitMQ Management Overview (`http://localhost:15672`)
Live connections, channels, exchanges, queues, and message rates across `api-service` and `worker-service`:
![RabbitMQ Overview](./docs/screenshots/rabbitmq-overview.jpg)

### 3. RabbitMQ Queues (`task_queue`, `task_retry_queue`, `task_dlq`)
Shows durable (`D`), TTL (`TTL`), dead-letter exchange (`DLX`), and dead-letter routing key (`DLK`) configuration:
![RabbitMQ Queues](./docs/screenshots/rabbitmq-queues.jpg)

### 4. Raw REST API Response (`GET /tasks`)
Structured JSON output reflecting completed tasks (`retryCount: 0`) and DLQ-exhausted tasks (`retryCount: 3`):
![API JSON Response](./docs/screenshots/api-json-response.jpg)

### 5. Docker Desktop Infrastructure Images
Containerized `mysql:8` and `rabbitmq:3-management` managed via `docker-compose.yml`:
![Docker Images](./docs/screenshots/docker-images.jpg)

---

## API Endpoints

| Feature | Method & Endpoint | Description |
|---|---|---|
| Web Console UI | `GET /` | Single-page dashboard for creating & tracking tasks |
| Create Task | `POST /tasks` | Persists task + outbox event and returns `201 Created` |
| Get Task by ID | `GET /tasks/{id}` | Returns a single task or `404` structured JSON error |
| Get All Tasks | `GET /tasks` | Returns all tasks |
| Paginated Tasks | `GET /tasks/paged?page=0&size=10` | Returns a `Page<Task>` |
| Filter by Status | `GET /tasks/status/{status}` | Filters by `PENDING`, `PROCESSING`, `COMPLETED`, or `FAILED` |
| Filter + Pagination | `GET /tasks/status/paged?status=FAILED&page=0&size=10` | Optional `status` filter with pagination |

### Sample Requests

**Create a normal task:**
```bash
curl -X POST http://localhost:8080/tasks \
  -H "Content-Type: application/json" \
  -d '{"taskType":"EMAIL","payload":"Order ID 123"}'
```

**Simulate failure (demo 3 retries + DLQ):**
```bash
curl -X POST http://localhost:8080/tasks \
  -H "Content-Type: application/json" \
  -d '{"taskType":"EMAIL","payload":"SIMULATE_FAILURE: mailbox unavailable"}'
```

---

## Database Tables (`task_platform`)

```mermaid
erDiagram
    TASKS ||--o{ TASK_OUTBOX : "tracked_by"
    TASKS ||--o{ TASK_EXECUTION_LOGS : "logs_attempts"

    TASKS {
        bigint id PK
        varchar task_type
        text payload
        varchar status
        int retry_count
        datetime create_at
        datetime processed_at
    }

    TASK_OUTBOX {
        bigint id PK
        bigint task_id
        varchar status
        datetime created_at
        datetime processed_at
    }

    TASK_EXECUTION_LOGS {
        bigint id PK
        bigint task_id
        int attempt
        varchar status
        datetime started_at
        datetime finished_at
        text error_message
    }
```

| Table | Written By | Purpose |
|---|---|---|
| `tasks` | `api-service` & `worker-service` | Core task state (`id`, `task_type`, `payload`, `status`, `retry_count`, `create_at`, `processed_at`) |
| `task_outbox` | `api-service` | Reliable outbox events (`PENDING` → `SENT`) |
| `task_execution_logs` | `worker-service` | Per-attempt audit trail (`attempt`, `status`, `started_at`, `finished_at`, `error_message`) |

---

## How to Run Locally

### Prerequisites
- **Java 21** (required by Gradle toolchain in `build.gradle`)
- **Docker** and **Docker Compose** (running via Docker Desktop)

> **macOS Java 21 setup (if not installed):**
> ```bash
> brew install openjdk@21
> sudo ln -sfn /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk /Library/Java/JavaVirtualMachines/openjdk-21.jdk
> /usr/libexec/java_home -v 21
> ```

### 1. Start MySQL & RabbitMQ with Docker Compose
From the repository root:
```bash
docker compose up -d
# Or, if using standalone docker-compose:
docker-compose up -d
```
Verify both containers (`task_platform_mysql` and `task_platform_rabbitmq`) are running:
```bash
docker ps
```
*(Wait ~10–15 seconds on first startup for MySQL to finish initializing `task_platform`.)*

### 2. Ensure Gradle Wrappers are Executable (one-time)
```bash
chmod +x api-service/gradlew worker-service/gradlew
```

### 3. Start Both Spring Boot Services
Open **two separate terminals** from the project root:

**Terminal 1 — API Service (`:8080`):**
```bash
cd api-service
./gradlew bootRun
```

**Terminal 2 — Worker Service (`:8081`):**
```bash
cd worker-service
./gradlew bootRun
```

### 4. Open & Test
- **Web Console:** `http://localhost:8080/`
- **RabbitMQ Management UI:** `http://localhost:15672` (Username: `guest` / Password: `guest`)
- **REST API:** `http://localhost:8080/tasks`

---

## Useful Docker, Database & Reset Commands

### View MySQL Database Tables
**Interactive MySQL shell inside the container:**
```bash
docker exec -it task_platform_mysql mysql -uroot -proot task_platform
```
Inside `mysql>`:
```sql
SHOW TABLES;
SELECT * FROM tasks;
SELECT * FROM task_outbox;
SELECT * FROM task_execution_logs;
```

**Quick one-liner from your terminal:**
```bash
docker exec task_platform_mysql mysql -uroot -proot task_platform -e "SELECT * FROM tasks; SELECT * FROM task_outbox; SELECT * FROM task_execution_logs;"
```

**GUI Client Connection (DBeaver / TablePlus / MySQL Workbench):**
- **Host:** `localhost` | **Port:** `3307` | **Database:** `task_platform` | **User:** `root` | **Password:** `root`

### Reset the System Back to Task ID `#1`

**Option A — Fast Reset (while Spring Boot services stay running):**
```bash
# 1. Truncate all tables and reset AUTO_INCREMENT to 1
docker exec task_platform_mysql mysql -uroot -proot task_platform -e "TRUNCATE TABLE task_execution_logs; TRUNCATE TABLE task_outbox; TRUNCATE TABLE tasks;"

# 2. Purge any remaining messages in RabbitMQ queues
docker exec task_platform_rabbitmq rabbitmqctl purge_queue task_queue
docker exec task_platform_rabbitmq rabbitmqctl purge_queue task_retry_queue
docker exec task_platform_rabbitmq rabbitmqctl purge_queue task_dlq
```

**Option B — Complete Clean Slate (wipe Docker volumes & restart):**
```bash
# Stop api-service & worker-service (Ctrl+C), then run:
docker-compose down -v
docker-compose up -d
```
Wait ~10–15 seconds for MySQL initialization, then restart `api-service` and `worker-service` (`./gradlew bootRun`). Hibernate (`ddl-auto=update`) recreates the empty tables automatically.

### Common Docker Commands
```bash
docker ps                                  # Check running containers
docker logs -f task_platform_mysql         # Tail MySQL logs
docker logs -f task_platform_rabbitmq      # Tail RabbitMQ logs
docker-compose stop                        # Pause containers (keeps DB data)
docker-compose down                        # Remove containers (keeps mysql_data volume)
docker-compose down -v                     # Remove containers AND mysql_data volume
```

---

## Project Structure

```text
distributed-task-processing-platform/
├── api-service/
│   ├── src/main/java/com/pushpak/taskplatform/api/
│   │   ├── config/          # RabbitMQ queues, exchanges, bindings
│   │   ├── controller/      # REST endpoints (/tasks)
│   │   ├── dto/             # Validated request payloads
│   │   ├── enums/           # TaskStatus (PENDING, PROCESSING, COMPLETED, FAILED)
│   │   ├── exception/       # GlobalExceptionHandler & TaskNotFoundException
│   │   ├── messaging/       # RabbitMQ TaskProducer
│   │   ├── model/           # JPA entities (Task, TaskOutbox)
│   │   ├── repository/      # Spring Data JPA repositories
│   │   └── service/         # TaskServiceImpl & OutboxPublisherImpl (@Scheduled)
│   └── src/main/resources/
│       ├── static/index.html # Single-page Web Console
│       └── application.properties
├── worker-service/
│   ├── src/main/java/com/pushpak/taskplatform/worker/
│   │   ├── config/          # RabbitMQ topology config
│   │   ├── consumer/        # TaskConsumer & DeadLetterConsumer
│   │   ├── enums/           # TaskStatus
│   │   ├── model/           # JPA entities (Task, TaskExecutionLog)
│   │   ├── repository/      # Atomic idempotency update & log repository
│   │   └── service/         # TaskProcessorFactory, EmailTaskProcessor, TaskExecutionLogServiceImpl
│   └── src/main/resources/
│       └── application.properties
├── docs/
│   ├── architecture.png
│   └── screenshots/         # Dashboard, RabbitMQ, JSON & Docker screenshots
├── docker-compose.yml       # MySQL 8 + RabbitMQ Management containers
└── README.md
```

---

## Tech Stack

- **Language:** Java 21
- **Framework:** Spring Boot `3.5.11` (Web, Validation, Data JPA, AMQP, Actuator)
- **Database:** MySQL 8
- **Message Broker:** RabbitMQ 3 (Management Plugin)
- **Build Tool:** Gradle (`8.14.4` Wrapper)
- **Infrastructure:** Docker & Docker Compose

---

## Future Enhancements

- Dockerfiles for `api-service` and `worker-service` (full-stack `docker-compose up`)
- Additional `TaskProcessor` implementations (`SMS`, `WEBHOOK`, `REPORT`)
- Database migrations with Flyway / Liquibase
- JWT Authentication & API Gateway
- Observability with Prometheus & Grafana

---

© 2026 Raghav Sharan Mishra. All rights reserved.
