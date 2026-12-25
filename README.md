# Tomato Live

Backend service for idempotent food ordering, HMAC-verified payment webhooks, and transactional outbox dispatch over Redis Streams.
Provides rider proximity matching, capacity-safe offer acceptance, live order tracking over Server-Sent Events (SSE), and deterministic delivery ETA.
Includes grounded customer support via Gemini native function calling backed by read-only database tools and deterministic delay classification.

## Architecture & Design Decisions

See [ARCHITECTURE.md](ARCHITECTURE.md) for the complete system design, Mermaid architecture diagram, locking protocol, ETA formula, database model (`V1`–`V10`), and engineering trade-offs.

Tomato Live is a modular Spring Boot monolith organized by domain (`auth`, `customer`, `restaurant`, `order`, `payment`, `rider`, `dispatch`, `support`, `eval`, `shared`). Controllers delegate business logic to transactional services backed by parameterized JDBC repositories (`JdbcTemplate`).

```mermaid
flowchart LR
    Client["Customer / Restaurant / Rider / Admin"] -->|Bearer JWT| API["Spring Boot REST API"]
    Pay["Payment Provider"] -->|X-Signature / Stripe-Signature| API
    API -->|Transactional JDBC| PG[("PostgreSQL 16")]
    PG -->|Outbox rows| Pub["OutboxDispatchPublisher"]
    Pub -->|XADD tomato:dispatch:events| Redis[("Redis 7 / Valkey Streams")]
    Redis -->|XREADGROUP / XCLAIM| Con["DispatchStreamConsumer"]
    Con --> Dispatch["DispatchService"]
    Dispatch -->|Offers & Assignments| PG
    API -->|SSE order-tracking + ETA| SSE["OrderTrackingBroadcaster"]
    API -->|Tool calling + ETA| Support["SupportService / Gemini"]
```

### Core Design Choices

- **Durable source of truth:** PostgreSQL 16 stores identity, menus, orders, payments, webhook audit records, dispatch offers, assignments, and outbox events. Schema changes are managed exclusively by Flyway migrations `V1`–`V10` (`validate-on-migrate: true`, `clean-disabled: true`, `baseline-on-migrate: false`, `out-of-order: false`).
- **Idempotency and financial safety:** `POST /api/orders` requires `Idempotency-Key` (trimmed, max `255` chars), computes a canonical SHA-256 request fingerprint, prices items server-side from `menu_items`, and replays the stored response snapshot on matching retries (`409 IDEMPOTENCY_KEY_CONFLICT` on mismatched payloads). `POST /api/payments/webhook` verifies HMAC-SHA256 over `<t>.<exact-raw-request-body>` using `MessageDigest.isEqual` before JSON parsing, deduplicates `event_id` with payload SHA-256 checks, validates amount/currency, and rejects `payment.succeeded` on `CANCELLED` orders (`409 ORDER_CANCELLED`).
- **Strict order state machine & payment gating:** Valid transitions are `PLACED → ACCEPTED | CANCELLED`, `ACCEPTED → READY | CANCELLED`, `READY → PICKED_UP`, and `PICKED_UP → DELIVERED`. Accepting an order (`PLACED → ACCEPTED`) requires `paymentStatus == SUCCEEDED` (otherwise `409 PAYMENT_REQUIRED`, including idempotent same-status checks). Skipping directly from `PLACED → READY` is rejected with `409 INVALID_ORDER_TRANSITION`.
- **Dispatch gate and transactional outbox:** Dispatch starts only when both `orders.status = READY` and `orders.payment_status = SUCCEEDED`. Both payment-first and readiness-first paths converge in PostgreSQL to emit a single `ORDER_READY_FOR_DISPATCH` row inside `outbox_events` in the same transaction as the state update. `ORDER_PAYMENT_SUCCEEDED` is emitted as a payment fact only and never triggers dispatch independently.
- **Background workers (`DispatchWorkerScheduler`):** Disabled by default (`WORKERS_ENABLED=false`); enabled in Docker Compose and `render.yaml` (`true`). Runs four non-overlapping `SmartLifecycle` jobs: outbox publisher (`FOR UPDATE SKIP LOCKED` + UUID `lock_token` fencing), stream consumer (`XREADGROUP` + paginated `XCLAIM`), bounded expiry sweeper (`30s` offer TTL), and bounded recovery sweeper for undispatched `READY` + `SUCCEEDED` orders.
- **Dispatch eligibility & locking:** Selects the nearest available, online rider (location updated within `60s`) within `DISPATCH_MAX_RADIUS_METERS` with remaining capacity (`active_assignments + reserved_offers < capacity`) using PostgreSQL Haversine distance. Row locking order (`order → offer → rider`) prevents double assignment and capacity overflow.
- **Deterministic ETA (`EtaCalculator`):** Computes straight-line Haversine distance (`6,371,000 m` Earth radius) from the assigned rider's fresh location (`<= 60s`) to the persisted delivery destination at an assumed average speed of `25 km/h`, rounded upward (`Math.ceil`) to whole minutes. Returns `etaAvailable = false` and `etaMinutes = null` for unassigned, stale, missing, invalid/non-finite coordinates, or terminal orders (`DELIVERED`, `CANCELLED`). Does **not** account for live traffic, road networks, or restaurant preparation time.
- **SSE tracking & graceful shutdown:** `GET /api/orders/{id}/track` streams named `order-tracking` events (`text/event-stream`) from committed state after authorization, emits `X-Accel-Buffering: no`, and retains Spring Security's `Cache-Control: no-cache, no-store, max-age=0, must-revalidate`. `OrderTrackingBroadcaster` computes ETA outside locks, caps streams at `50` subscribers per order (`300s` timeout), and implements `SmartLifecycle` (`phase = 2147482624`) plus `DisposableBean` so active streams complete before Tomcat stops.
- **Grounded AI support (`POST /api/support/ask`):** Uses native Gemini REST function calling (`RestClient` + `ObjectMapper`, default model `gemini-3.5-flash-lite`) over four read-only order-scoped tools paired with deterministic `DelayClassifier` output and backend-calculated `EtaCalculator` values. Fails closed with `503 SUPPORT_AI_UNAVAILABLE` when `GEMINI_API_KEY` is blank or the provider errors/times out.
- **Authentication, RBAC & standardized errors:** Stateless HS256 Bearer JWTs with BCrypt password hashing and role-based `@PreAuthorize` checks (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`). `OrderStatusService` checks ownership and role-target authorization before its idempotent same-status short-circuit. `GlobalExceptionHandler` returns consistent `ApiError` JSON responses.

### Feature Status

| Requirement | Status | Notes |
| --- | --- | --- |
| M1 — Auth, RBAC, Menus & Idempotent Orders | Implemented & verified locally | JWT + BCrypt, server-side pricing, `Idempotency-Key`, `OrderResponse` (`id`, `status`, `total`) |
| M2 — HMAC Payment Webhooks & State Gating | Implemented & verified locally | `X-Signature` / `Stripe-Signature`, replay protection, `409 PAYMENT_REQUIRED`, rejects `PLACED → READY` |
| M3 — Transactional Outbox & Redis Streams Dispatch | Implemented & verified locally | `outbox_events` (`V4`/`V8`), `FOR UPDATE SKIP LOCKED`, `lock_token` fencing, `XREADGROUP` / `XCLAIM`, recovery sweep (`V10`) |
| M4 — Rider Availability, Location, Offers & Concurrency | Implemented & verified locally | `60s` freshness, `30s` offer TTL, `order → offer → rider` locking, capacity `1`–`2`, evaluator actor bootstrap up to `100` riders |
| M5 — Live Order Tracking (SSE) & Deterministic ETA | Implemented & verified locally | `GET /api/orders/{id}/track` (`order-tracking`), `eta_minutes`/`eta_available` via shared `EtaCalculator` (`25 km/h` straight-line Haversine) |
| M6 — OpenAPI Spec, Docs & Deployment Blueprint | Implemented & live docs/health verified | `/swagger-ui/index.html` (`200`), `/docs` (`302` redirect), `/v3/api-docs` (`200`), `/actuator/health` (`200 UP`); `Dockerfile`, `docker-compose.yml`, free-tier `render.yaml`, `README.md`, `ARCHITECTURE.md` |
| M7 — Grounded AI Customer Support | Implemented & mocked-tested locally | `POST /api/support/ask`, `gemini-3.5-flash-lite`, 4 read-only tools, `DelayClassifier`, shared ETA; **live Gemini API call not yet verified** |
| G1 — Evaluator Bootstrap (`POST /api/eval/actors`) | Implemented & verified locally | Default disabled (`EVAL_ACTORS_ENABLED=false`, omitted from live OpenAPI when disabled), supports up to `100` riders, returns `capacity` on riders, seeds restaurant menus |
| G2 — Moving-Rider Simulator | Not implemented | No built-in moving-rider simulator service or endpoint exists; tests drive `POST /api/riders/{id}/location` directly |

### Key Limitations & Trade-offs

- **Single-instance SSE state:** `OrderTrackingBroadcaster` stores subscribers in memory. Deploy a single replica unless a cross-instance pub/sub fan-out layer is added.
- **Spatial lookup without spatial index:** Eligible-rider matching uses Haversine distance over `riders` rows in PostgreSQL rather than PostGIS or Redis GEO.
- **ETA simplifications:** Straight-line Haversine distance at `25 km/h` rounded up to whole minutes; no live traffic, road-network routing, or restaurant preparation time.
- **Live external verification scope:** Read-only deployment checks passed against Render (`/` `401` expected, `/actuator/health` `200 UP`, `/docs` `302`, `/swagger-ui/index.html` `200`, `/v3/api-docs` `200`). Live end-to-end write workflows (orders, payment webhooks, Valkey Streams dispatch, offer acceptance, live SSE/ETA) and live Gemini API execution (`POST /api/support/ask`) have **not** been independently verified in this audit.
- **Rider location response `online: false` rounding edge case:** On Linux, `Clock.systemUTC()` returns nanosecond precision while PostgreSQL `TIMESTAMPTZ` stores microseconds and rounds sub-microsecond nanoseconds `>= 500` upward. `RiderStateService` reads back `location_updated_at` from `RETURNING` and immediately evaluates `!Duration.between(locationUpdatedAt, now).isNegative()`, which can return `online: false` on roughly half of immediate location-update responses (dispatch worker checks later are unaffected).
- **Unimplemented good-to-have features:** Beyond `G2` (moving-rider simulator), batch dispatch, surge-aware assignment, and general API rate limiting are not implemented (only the `50`-subscriber SSE cap per order exists).
- **Free-tier hosting trade-offs:** Render Free sleeps after `15` minutes idle (`~1 min` cold start) and Valkey Free (`25 MB` RAM, `50` connections) has no disk persistence; PostgreSQL remains the durable source of truth and the recovery sweep requeues undispatched `READY` + `SUCCEEDED` orders after a restart.
- **Plaintext Redis client config:** `RedisConfiguration` configures standalone host, port, database, timeout, and optional password without TLS (`rediss://`) or ACL username support.
- **No SSE keep-alive heartbeat:** Silent streams rely on the `300s` `SseEmitter` timeout and proxy settings.
- **Fixed runtime constants:** Offer TTL (`30s`), rider online freshness (`60s`), ETA speed (`25 km/h`), and stream key (`tomato:dispatch:events`) are defined in code.
- **Currency & rider rejection route:** Currency is `INR` only (`V7`). `DispatchService.rejectOffer(...)` exists internally; no public HTTP endpoint is exposed for explicit rider rejection.
- **Outdated load report baseline:** `DispatchLoadIT` last passed in Cycle 45 (prior to Cycles 47–60 changes) and has not yet been re-run on the current commit.

### AI Usage Log

- **GitHub Copilot:** Assisted with implementation guidance, debugging, test planning, and documentation support.
- **Google Antigravity:** Assisted with workspace inspection, TDD cycle execution, PostgreSQL/Redis integration verification, code/documentation audits, and repository maintenance.
- **ChatGPT:** Assisted with requirements breakdown, architecture and contract review, debugging ideas, and documentation drafting.
- All suggestions, code, tests, and documentation were reviewed and validated by the developer, who retained responsibility for the final implementation and testing. No unverified test results, live flows, or credentials are claimed as completed.

## Tech Stack & Trade-offs

| Component | Technology & Version | Notes / Trade-off |
| --- | --- | --- |
| Language & Runtime | Java `21` | Immutable records, modern switch/stream APIs, Eclipse Temurin 21 in Docker |
| Framework | Spring Boot `3.5.16` | Web, Security, Validation, JDBC, Data Redis, Actuator, `RestClient` |
| Database | PostgreSQL `16` | ACID transactions, `FOR UPDATE SKIP LOCKED`, partial indexes, `NUMERIC(12,2)` |
| Migrations | Flyway (`flyway-core`, `flyway-database-postgresql`) | Strict forward-only SQL migrations (`V1`–`V10`) |
| Persistence | Spring JDBC (`JdbcTemplate`, HikariCP) | Explicit SQL, locking order, and conflict handling over ORM magic |
| Messaging | Redis `7` / Valkey 8 Streams (Lettuce) | Consumer groups with `XREADGROUP` / `XCLAIM`; Redis repositories disabled |
| Security & Auth | Spring Security, BCrypt, Nimbus JOSE+JWT `10.11.1` | Stateless HS256 JWT; requires `>= 32`-byte `JWT_SECRET` |
| AI Support Client | Native Gemini REST (`RestClient` + Jackson) | Multi-turn function calling (`gemini-3.5-flash-lite`); zero extra AI SDK dependency |
| API Docs | springdoc-openapi `2.8.17` | OpenAPI 3 JSON at `/v3/api-docs` and Swagger UI at `/docs` |
| Build & Containers | Maven Wrapper, Docker, Docker Compose | Multi-stage Alpine build running as non-root `tomatolive` |

## Local Setup Instructions

### Prerequisites

- Docker Desktop / Docker Engine with Compose (recommended), **or**
- Java `21`, PostgreSQL `16`, and Redis `7` for running directly with Maven Wrapper.

### 1. Clone the repository

```bash
git clone https://github.com/shivarajrathod08/tomato-live-backend.git
cd tomato-live-backend
git checkout feat/tomato-live-backend
```

### 2. Configure environment variables

Copy `.env.example` to `.env` and replace placeholder secrets with strong values (`JWT_SECRET` must be at least 32 UTF-8 bytes; never commit `.env`):

```powershell
Copy-Item .env.example .env
```

```bash
cp .env.example .env
```

### 3. Option A — Start with Docker Compose (recommended)

```bash
docker compose up -d --build
```

PostgreSQL 16 and Redis 7 (`--appendonly yes`, password-protected) start with persistent volumes and health checks. The `app` container waits for both dependencies, runs Flyway `V1`–`V10` automatically on startup, and sets `WORKERS_ENABLED=true`.

### 4. Option B — Run locally with Maven Wrapper

Start PostgreSQL 16 and Redis 7, export the variables below in your shell, and start the app (Flyway `V1`–`V10` runs on startup):

```powershell
.\mvnw.cmd spring-boot:run
```

```bash
./mvnw spring-boot:run
```

### 5. Verify startup & documentation

- **Health check:** `http://localhost:8080/actuator/health` (returns status only; `show-details: never`)
- **Swagger UI:** `http://localhost:8080/docs`
- **OpenAPI JSON:** `http://localhost:8080/v3/api-docs`

### Environment Variables

Every variable in `.env.example` binds directly in `src/main/resources/application.yml`:

| Variable | Requirement / Default | Purpose |
| --- | --- | --- |
| `PORT` / `SERVER_PORT` | Optional (`8080`) | HTTP bind port; `PORT` takes precedence over `SERVER_PORT`. |
| `DB_URL` | **Required** (empty default) | PostgreSQL JDBC URL (`jdbc:postgresql://<host>:<port>/<db>`). |
| `DB_USERNAME` | **Required** (empty default) | PostgreSQL username. |
| `DB_PASSWORD` | **Required** (empty default) | PostgreSQL password. |
| `REDIS_HOST` | **Required** (empty default) | Redis / Valkey hostname. |
| `REDIS_PORT` | **Required** (`0` fails validation) | Redis / Valkey port (`1`–`65535`). |
| `REDIS_DATABASE` | Optional (`0`) | Redis database index (`>= 0`). |
| `REDIS_TIMEOUT_SECONDS` | **Required** (`0` fails validation) | Socket and command timeout in seconds (e.g., `5`). |
| `REDIS_PASSWORD` | Optional (blank allowed) | Redis password; recommended in non-local environments. |
| `JWT_SECRET` | **Required** (empty default) | HS256 signing secret (at least 32 UTF-8 bytes). |
| `JWT_EXPIRATION_SECONDS` | Optional (`3600`) | Access token lifetime in seconds. |
| `PAYMENT_WEBHOOK_SECRET` | **Required** (empty default) | HMAC-SHA256 webhook verification secret. |
| `PAYMENT_WEBHOOK_TOLERANCE_SECONDS` | Optional (`300`) | Allowed webhook timestamp skew in seconds. |
| `DISPATCH_MAX_RADIUS_METERS` | Optional (`10000`) | Maximum rider search radius in meters. |
| `EVAL_ACTORS_ENABLED` | Optional (`false`) | Enables `POST /api/eval/actors`. Keep `false` in production. |
| `WORKERS_ENABLED` | Optional (`false`; `true` in Compose & `render.yaml`) | Enables `DispatchWorkerScheduler`. |
| `WORKERS_ID` | Optional (`tomato-worker-1`) | Outbox lease owner identifier. |
| `DISPATCH_CONSUMER_GROUP` | Optional (`tomato-dispatch-workers`) | Redis Streams consumer group name. |
| `DISPATCH_CONSUMER_NAME` | Optional (`worker-1`) | Redis Streams consumer name. |
| `WORKERS_OUTBOX_BATCH_SIZE` | Optional (`25`) | Max outbox rows claimed per poll. |
| `WORKERS_OUTBOX_LEASE_DURATION` | Optional (`30s`) | Outbox claim lease duration. |
| `WORKERS_OUTBOX_RETRY_DELAY` | Optional (`5s`) | Backoff after transient publish failure. |
| `WORKERS_OUTBOX_POLL_INTERVAL` | Optional (`1s`) | Outbox poll interval. |
| `WORKERS_STREAM_BATCH_SIZE` | Optional (`10`) | Max Redis Stream messages consumed per poll. |
| `WORKERS_STREAM_BLOCK_TIMEOUT` | Optional (`0s`) | Bounded `XREADGROUP` block timeout. |
| `WORKERS_STREAM_MIN_IDLE_TIME` | Optional (`60s`) | Idle threshold before `XCLAIM` recovery. |
| `WORKERS_STREAM_POLL_INTERVAL` | Optional (`1s`) | Stream consumer poll interval. |
| `WORKERS_EXPIRY_BATCH_SIZE` | Optional (`100`) | Max expired offers processed per sweep. |
| `WORKERS_EXPIRY_POLL_INTERVAL` | Optional (`5s`) | Expired-offer sweep interval. |
| `WORKERS_RECOVERY_BATCH_SIZE` | Optional (`100`) | Max stranded orders inspected per sweep. |
| `WORKERS_RECOVERY_POLL_INTERVAL` | Optional (`5s`) | Recovery sweep interval. |
| `GEMINI_API_KEY` | Optional (empty default) | Optional for application startup; required for live `POST /api/support/ask` Gemini calls. Configure via the dashboard (`sync: false`) — never commit it to Git. When absent/blank, support returns `503 SUPPORT_AI_UNAVAILABLE`. |
| `SUPPORT_AI_BASE_URL` | Optional (`https://generativelanguage.googleapis.com`) | Gemini REST API base URL. |
| `SUPPORT_AI_MODEL` | Optional (`gemini-3.5-flash-lite`) | Gemini model name for grounded tool-calling support. |
| `SUPPORT_AI_TIMEOUT_SECONDS` | Optional (`15`) | Connect and read timeout for Gemini support requests. |

Docker Compose also accepts optional `POSTGRES_DB` (default `tomatolive`) and `APP_PORT` (default `8080`).

### Free-Tier Deployment Blueprint (Render Free + Neon Free + Valkey Free)

`render.yaml` defines a strictly free-tier Render Blueprint (`plan: free` only) pairing a Docker web service (`tomato-live-backend`) with a private Render Key Value instance (`tomato-live-redis`, Valkey 8, `maxmemoryPolicy: noeviction`, `ipAllowList: []`) and an external Neon Free PostgreSQL database:

- **Manual dashboard values required (`sync: false`):** set `DB_URL` to your Neon **direct** (non-pooled) JDBC URL with `?sslmode=require` so Flyway migrations run cleanly, plus `DB_USERNAME`, `DB_PASSWORD`, and `PAYMENT_WEBHOOK_SECRET`. `GEMINI_API_KEY` is also declared with `sync: false` and is optional for startup (required only for live `POST /api/support/ask` responses; omit to keep support failing closed with `503 SUPPORT_AI_UNAVAILABLE`). Never commit secrets to Git.
- **Auto-wired values:** `JWT_SECRET` uses `generateValue: true`; `REDIS_HOST` and `REDIS_PORT` bind from `tomato-live-redis` over Render's private network (`REDIS_PASSWORD` stays blank by default); `SUPPORT_AI_MODEL` defaults to `gemini-3.5-flash-lite`; `SERVER_PORT` is omitted so Render's injected `PORT` applies automatically.
- **Region alignment:** choose the Render region nearest to your Neon project when importing the Blueprint. Both Render services must share the same region for private networking.
- **Free-tier operating constraints:** Render Free Web Services sleep after `15` minutes without inbound traffic (`~1 min` cold start), and Render Free Key Value (`25 MB` RAM, `50` connections, Valkey 8) has no disk persistence. Do **not** add external uptime pingers to keep Render awake 24/7, because active background workers poll PostgreSQL continuously and would prevent Neon's `5`-minute autosuspend (risking exhaustion of Neon's monthly compute allowance). After a Key Value restart or wipe, `DispatchStreamConsumer` recreates the stream/group via `MKSTREAM`, and `DispatchWorkerScheduler`'s recovery sweep requeues undispatched `READY` + `SUCCEEDED` orders from PostgreSQL.

## How to Run Tests

### Default suite (no Docker required)

PostgreSQL, Redis, and load integration tests skip automatically when their opt-in environment variables are unset.

```powershell
.\mvnw.cmd test
```

```bash
./mvnw test
```

Latest verified result on `4b0cf73` (with `GEMINI_API_KEY` and `TEST_*` unset): **`478/478` passing** (`0` failures, `0` errors, `0` skipped).
- Cycle 60 baseline (`f5919b8`): `477/477` passing (`+1` documentation contract test added in Cycle 61).

### Focused test classes

```powershell
.\mvnw.cmd test "-Dtest=EtaCalculatorTest,OrderTrackingEtaContractTest,DeploymentReadinessContractTest"
```

```bash
./mvnw test -Dtest=EtaCalculatorTest,OrderTrackingEtaContractTest,DeploymentReadinessContractTest
```

### Opt-in PostgreSQL 16 & Redis 7 integration tests

Point these variables at **disposable loopback** test instances (safety guards reject non-loopback hosts or unexpected database names; use database `tomato_live_test`):

- PostgreSQL (`@Tag("postgres")`): `TEST_DB_URL` (`jdbc:postgresql://127.0.0.1:<port>/tomato_live_test`), `TEST_DB_USERNAME`, `TEST_DB_PASSWORD`
- Redis (`@Tag("redis")`): `TEST_REDIS_HOST` (`127.0.0.1`), `TEST_REDIS_PORT`, `TEST_REDIS_DATABASE`, `TEST_REDIS_TIMEOUT_SECONDS`, `TEST_REDIS_PASSWORD`

```powershell
.\mvnw.cmd test "-Dtest=OrderTrackingSsePostgresIT,SupportQueryRepositoryPostgresIT,SupportAskPostgresIT,DispatchOfferPostgresIT,OrderStatusAndQueryPostgresIT,EvaluatorJourneyPostgresIT"
```

Latest verified PostgreSQL 16 + Redis 7 integration runs:
- **Cycle 60 batch (`31/31` passing):** `OrderTrackingSsePostgresIT` (`6/6`), `SupportQueryRepositoryPostgresIT` (`2/2`), `SupportAskPostgresIT` (`2/2`), `DispatchOfferPostgresIT` (`13/13`), `OrderStatusAndQueryPostgresIT` (`7/7`), `EvaluatorJourneyPostgresIT` (`1/1`).
- **Cycle 57 full PG16 + Redis7 batches (`109/109` passing prior to Cycle 60):** covered identity, order creation, readiness, menus, evaluator actors (`100` riders), payments, outbox, streams, workers, and recovery.
- **Test-isolation caveat:** Running all 12+ `@SpringBootTest` PostgreSQL/Redis classes together in one JVM can exceed PostgreSQL's default `max_connections = 100` across cached HikariCP pools and let `DispatchWorkerStartupIT`'s cached scheduler race `DispatchRecoveryObservedIT`'s Mockito spy. Run those suites in smaller groups or individually.

### Opt-in dispatch load test (`DispatchLoadIT`)

Exercises 100 riders (capacity `2`), 300 orders over a `120s` window against disposable loopback PostgreSQL 16 and Redis 7 when `TEST_LOAD_ENABLED=true` is set alongside `TEST_DB_*` and `TEST_REDIS_*`:

```powershell
.\mvnw.cmd test "-Dtest=DispatchLoadIT"
```

Writes a JSON report to `target/load-reports/dispatch-load-report.json` (gitignored). Last recorded run (Cycle 45, prior to Cycles 47–60): `300/300` orders submitted and delivered in `120.08 s`, `overallPassed: true`.

## API Endpoints

All authenticated endpoints require `Authorization: Bearer <jwt>`. Errors use the standardized `ApiError` JSON body (`timestamp`, `status`, `error`, `message`, `path`, `code`, `details`).

### Authentication

| Method | Path | Auth | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/auth/register` | Public | `name`, `email`, `password` (`8` chars–`72` UTF-8 bytes) | `201`: `userId`, `customerId`, `name`, `email`, `role` | `400 VALIDATION_ERROR`, `409` duplicate email |
| `POST` | `/api/auth/login` | Public | `email`, `password` | `200`: `accessToken`, `tokenType`, `expiresIn` | `400 VALIDATION_ERROR`, `401` invalid credentials |

### Restaurant Menu & Readiness

| Method | Path | Auth / Role | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `GET` | `/api/restaurants/{id}/menu` | Any authenticated role | Path `id` (restaurant UUID) | `200`: `restaurantId`, `items[]` (`id`, `name`, `price`, `available`) | `400 VALIDATION_ERROR`, `401 UNAUTHORIZED`, `404 RESTAURANT_NOT_FOUND` |
| `POST` | `/api/orders/{orderId}/ready` | `RESTAURANT` (owner) | Path `orderId` | `200`: `orderId`, `status`, `paymentStatus` | `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND`, `409 INVALID_ORDER_TRANSITION` (e.g. `PLACED → READY` is rejected) |

### Order Creation & Retrieval

| Method | Path | Auth / Role | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/orders` | `CUSTOMER` | Header `Idempotency-Key`; body: `restaurantId`, `deliveryLatitude`, `deliveryLongitude`, `items[]` (`1`–`50` items; `menuItemId`, `quantity` `1`–`100`) | `201`: `id`, `customerId`, `restaurantId`, `status`, `paymentStatus`, `total`, `deliveryLatitude`, `deliveryLongitude`, `items[]`, `createdAt` | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 MENU_ITEM_NOT_FOUND`, `409 MENU_ITEM_UNAVAILABLE` / `IDEMPOTENCY_KEY_CONFLICT` |
| `GET` | `/api/orders/{id}` | Owning `CUSTOMER`, owning `RESTAURANT`, assigned `RIDER`, or `ADMIN` | Path `id` | `200`: same `OrderResponse` shape (`id`, `status`, `total`, etc.) | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND` |

### Order Status Updates

| Method | Path | Auth / Role | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/orders/{id}/status` | `RESTAURANT` (owner: `ACCEPTED`, `READY`, `CANCELLED`) or assigned `RIDER` (`PICKED_UP`, `DELIVERED`) | `{"status":"ACCEPTED"}` (valid enum: `PLACED`, `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED`) | `200`: `orderId`, `status`, `paymentStatus` | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND`, `409 PAYMENT_REQUIRED` (`PLACED → ACCEPTED` before payment), `409 INVALID_ORDER_TRANSITION` (e.g. `PLACED → READY`) |

### Payment Webhook

| Method | Path | Auth | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/payments/webhook` | HMAC-SHA256 (`X-Signature` or `Stripe-Signature`: `t=<unix_seconds>,v1=<hex_hmac>` over `<timestamp>.<raw_request_body>`) | Nested evaluator format: `{"id":"...","type":"payment.succeeded","data":{"order_id":"...","amount":150.00}}` (or flat format). Supports `payment.succeeded` and `payment.failed`. | `200` (empty body; duplicate identical replays are idempotent) | `400 INVALID_WEBHOOK_EVENT`, `401 INVALID_WEBHOOK_SIGNATURE`, `404 ORDER_NOT_FOUND`, `409 PAYMENT_AMOUNT_MISMATCH` / `PAYMENT_CURRENCY_MISMATCH` / `PAYMENT_STATE_CONFLICT` / `ORDER_CANCELLED` / `WEBHOOK_EVENT_CONFLICT` |

Configure the signing secret via `PAYMENT_WEBHOOK_SECRET` in the deployment environment (for evaluator deployments, set it to `<EVALUATOR_SUPPLIED_WEBHOOK_SECRET>`; never commit real secrets to the repository). Signature verification runs against the exact raw request bytes before JSON parsing.

### Rider Location, Offers & Acceptance

| Method | Path | Auth / Role | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `PUT` | `/api/riders/me/availability` | `RIDER` | `{"available":true}` | `200`: `riderId`, `available`, `online`, `latitude`, `longitude`, `locationUpdatedAt` | `400 VALIDATION_ERROR`, `401`, `403`, `404 RIDER_NOT_FOUND` |
| `PUT` | `/api/riders/me/location` | `RIDER` | `{"latitude":17.385,"longitude":78.4867}` | `200`: `RiderStatusResponse` | `400 VALIDATION_ERROR`, `401`, `403`, `404 RIDER_NOT_FOUND` |
| `POST` | `/api/riders/{id}/location` | `RIDER` (own ID only) | `{"lat":17.385,"lng":78.4867}` | `200`: `RiderStatusResponse` | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 RIDER_NOT_FOUND` |
| `GET` | `/api/riders/{id}/offers` | `RIDER` (own ID only) | Path `id` | `200`: `{"offers":[{"offer_id":"...","order_id":"..."}]}` | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 RIDER_NOT_FOUND` |
| `POST` | `/api/riders/{id}/offers/{offerId}/accept` | `RIDER` (own ID only) | Path `id`, `offerId` | `200`: `offer_id`, `order_id`, `rider_id`, `status` | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 RIDER_NOT_FOUND` / `OFFER_NOT_FOUND`, `409 OFFER_EXPIRED` / `OFFER_NOT_PENDING` |

### Order Tracking (SSE)

| Method | Path | Auth / Role | Response | Key Errors |
| --- | --- | --- | --- | --- |
| `GET` | `/api/orders/{id}/track` | Owning `CUSTOMER`, owning `RESTAURANT`, assigned `RIDER`, or `ADMIN` | `200` `text/event-stream` (`X-Accel-Buffering: no`, `Cache-Control: no-cache, no-store, max-age=0, must-revalidate`), named event `order-tracking`: `order_id`, `status`, `rider_id`, `rider_lat`, `rider_lng`, `location_updated_at`, `eta_minutes`, `eta_available` (`eta_minutes` is `null` and `eta_available` is `false` when unavailable) | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND`, `429 TOO_MANY_SUBSCRIBERS`, `503 SERVICE_SHUTTING_DOWN` |

Order tracking is implemented strictly via SSE (no WebSocket endpoint exists).

### AI Order Support

| Method | Path | Auth / Role | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/support/ask` | `CUSTOMER` (owner only) | `{"orderId":"<uuid>","question":"Why is my order late?"}` (`question` max `500` chars) | `200`: `orderId`, `answer`, `delayReason`, `evidence[]`, `etaAvailable`, `etaMinutes` (`null` when unavailable) | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND`, `503 SUPPORT_AI_UNAVAILABLE` |

`POST /api/support/ask` uses Gemini native function calling (`gemini-3.5-flash-lite` default) over four read-only order-scoped tools (`getOrderInformation`, `getRiderAssignmentAndLocation`, `getDispatchInformation`, `getDelayClassificationFacts`) paired with deterministic backend delay classification (`NO_RIDER_ASSIGNED`, `DISPATCH_RETRIES`, `RIDER_LOCATION_STALE`, `RESTAURANT_PREPARATION_DELAY`, `PAYMENT_PENDING`, `NO_DELAY_DETECTED`, `INSUFFICIENT_DATA`) and the shared `EtaCalculator` straight-line estimate. Stale rider coordinates (`> 60s`) are omitted. When `GEMINI_API_KEY` is unset or the provider times out/errors, the endpoint returns `503 SUPPORT_AI_UNAVAILABLE`. Automated tests verify this contract against deterministic mocked HTTP responses (including `thoughtSignature` preservation and SSE ↔ AI support ETA parity); live Gemini API verification has not yet been performed.

### Evaluator Actor Bootstrap & Operations

| Method | Path | Auth | Request / Behavior | Response |
| --- | --- | --- | --- | --- |
| `POST` | `/api/eval/actors` | Public only when `EVAL_ACTORS_ENABLED=true` (disabled by default) | `riders` (`0`–`100`), `restaurants` (`0`–`50`), `customers` (`0`–`50`), `near` (`lat`, `lng`), `rider_capacity` (`1`–`2`) | `201`: `riders[]` (`id`, `user_id`, `token`, `capacity`), `restaurants[]` (`id`, `user_id`, `token`), `customers[]` (`id`, `user_id`, `token`) |
| `GET` | `/actuator/health` | Public | Readiness probe | `200`: `{"status":"UP"}` |
| `GET` | `/docs` | Public | Interactive Swagger UI redirect | `302` → `/swagger-ui/index.html` |
| `GET` | `/swagger-ui/index.html` | Public | Interactive Swagger UI | `200` HTML |
| `GET` | `/v3/api-docs` | Public | OpenAPI 3 JSON specification | `200` JSON |

> **Note on `POST /api/eval/actors` in OpenAPI:** `EvalActorsController` is implemented and tested locally (`EvaluatorActorBootstrapPostgresIT` `15/15`), but annotated with `@ConditionalOnProperty(name = "tomato.eval.actors-enabled", havingValue = "true")`. When `EVAL_ACTORS_ENABLED=false` (the default and the value in `render.yaml`), Spring does not register the controller bean, so `/api/eval/actors` is intentionally omitted from live `/v3/api-docs` and Swagger UI until enabled.

## Demo Credentials / Live URL

- **Live API Base URL:** https://tomato-live-backend-md4k.onrender.com
- **Swagger UI (primary interactive docs):** https://tomato-live-backend-md4k.onrender.com/swagger-ui/index.html (verified `200 OK`; `/docs` returns `302` redirect here)
- **OpenAPI JSON:** https://tomato-live-backend-md4k.onrender.com/v3/api-docs (verified `200 OK`, OpenAPI `3.1.0`, `15` paths while `EVAL_ACTORS_ENABLED=false`)
- **Health endpoint:** https://tomato-live-backend-md4k.onrender.com/actuator/health (verified `200 OK`, `{"status":"UP","groups":["liveness","readiness"]}`)
- **Root `/` behavior:** Requesting `https://tomato-live-backend-md4k.onrender.com/` returns `401 Unauthorized` because authentication is required by default for unpermitted routes (`SecurityConfiguration`). This is expected and does **not** indicate that the deployment is unavailable. Documentation (`/swagger-ui/index.html`, `/docs`, `/v3/api-docs`) and `/actuator/health` are public; API operations require a Bearer JWT (except `/api/auth/register`, `/api/auth/login`, HMAC-signed `/api/payments/webhook`, and `/api/eval/actors` when enabled).
- **Live verification caveat:** Only the read-only endpoints above were verified in this audit; live end-to-end write workflows and live Gemini API execution (`POST /api/support/ask`) were not re-executed here.
- **Static demo credentials:** None are committed or hardcoded. Register standard customers via `POST /api/auth/register` and sign in via `POST /api/auth/login`.
- **Dynamic evaluation actors:** Evaluator actors can be created **only** when `EVAL_ACTORS_ENABLED=true` is set in an isolated environment (supports up to `100` riders per request; keep `false` in production):

```bash
curl -s -X POST http://localhost:8080/api/eval/actors \
  -H 'Content-Type: application/json' \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":17.385,"lng":78.4867},"rider_capacity":2}'
```

Each rider entry returns `id`, `user_id`, `token`, and `capacity`. Each restaurant and customer entry returns `id`, `user_id`, and `token`. Each bootstrapped restaurant is transactionally seeded with available menu items (`Classic Dosa` at `150.00` INR and `Filter Coffee` at `60.00` INR), discoverable via `GET /api/restaurants/{id}/menu` using any returned actor token.
