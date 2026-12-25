# Tomato Live

Backend service for food-order creation, HMAC-verified payment webhooks, transactional outbox dispatch over Redis Streams, rider offer acceptance, and live order tracking via Server-Sent Events (SSE).

## Architecture & Design Decisions

Tomato Live is a modular Spring Boot monolith organized by domain (`auth`, `customer`, `restaurant`, `order`, `payment`, `rider`, `dispatch`, `eval`, `shared`). Controllers delegate business logic to transactional services backed by parameterized JDBC repositories (`JdbcTemplate`).

```mermaid
flowchart LR
    Client["Customer / Restaurant / Rider"] -->|Bearer JWT| API["Spring Boot REST API"]
    Pay["Payment Provider"] -->|X-Signature / Stripe-Signature| API
    API -->|Transactional JDBC| PG[("PostgreSQL 16")]
    PG -->|Outbox rows| Pub["OutboxDispatchPublisher"]
    Pub -->|XADD tomato:dispatch:events| Redis[("Redis 7 Streams")]
    Redis -->|XREADGROUP / XCLAIM| Con["DispatchStreamConsumer"]
    Con --> Dispatch["DispatchService"]
    Dispatch -->|Offers & Assignments| PG
    API -->|SSE order-tracking| SSE["OrderTrackingBroadcaster"]
```

### Core Design Choices

- **Durable source of truth:** PostgreSQL 16 stores identity, menus, orders, payments, webhook audit records, dispatch offers, assignments, and outbox events. Schema changes are managed exclusively by Flyway migrations `V1`–`V10` (`validate-on-migrate: true`, `clean-disabled: true`, `baseline-on-migrate: false`, `out-of-order: false`).
  - `V1__create_identity_schema.sql`: `users`, `customers`, `restaurants`, `riders`
  - `V2__create_order_schema.sql`: `orders`, `order_items`, `order_status_history`
  - `V3__create_payment_schema.sql`: `payments`, `payment_webhook_events`
  - `V4__create_dispatch_schema.sql`: `dispatch_offers`, `rider_assignments`, `outbox_events`
  - `V5__create_menu_schema.sql`: `menu_items`
  - `V6__reject_nan_menu_item_price.sql`: rejects `NaN` on `menu_items.price`
  - `V7__add_order_currency.sql`: `orders.currency` restricted to `INR`
  - `V8__add_outbox_stream_record_id_and_lock_token.sql`: outbox `stream_record_id`, per-claim UUID `lock_token`, and stale-lease index
  - `V9__add_rider_location.sql`: nullable rider coordinates and update timestamp with range/`NaN` checks
  - `V10__add_dispatch_recovery_index.sql`: partial index for recoverable `READY` + `SUCCEEDED` orders
- **Idempotency and financial safety:**
  - `POST /api/orders` requires `Idempotency-Key` (trimmed, max `255` chars), computes a canonical SHA-256 request fingerprint, prices items server-side from `menu_items`, and replays the stored response snapshot on matching retries (`409 IDEMPOTENCY_KEY_CONFLICT` on mismatched payloads).
  - `POST /api/payments/webhook` verifies HMAC-SHA256 over `<t>.<exact-raw-request-body>` using `MessageDigest.isEqual` before JSON parsing, rejects duplicate/malformed headers and out-of-window timestamps, deduplicates `event_id` with payload SHA-256 checks, rejects amount/currency mismatches, and rejects `payment.succeeded` on `CANCELLED` orders (`409 ORDER_CANCELLED`) with full transactional rollback.
- **Dispatch gate and transactional outbox:** Dispatch starts only when both `orders.status = READY` and `orders.payment_status = SUCCEEDED`. Both payment-first and readiness-first paths converge in PostgreSQL to emit a single `ORDER_READY_FOR_DISPATCH` row inside `outbox_events` in the same transaction as the state update. `ORDER_PAYMENT_SUCCEEDED` is emitted as a payment fact only and never triggers dispatch independently. `OrderReadinessService` delegates to `OrderStatusService` so readiness rules, role checks, and outbox writes live in one place.
- **Background workers (`DispatchWorkerScheduler`):** Disabled by default (`WORKERS_ENABLED=false`) and enabled in Docker Compose (`true`). Runs four non-overlapping `SmartLifecycle` jobs:
  1. **Outbox publisher:** Claims eligible `PENDING`/expired rows atomically via `FOR UPDATE SKIP LOCKED` with per-claim UUID `lock_token` fencing, publishes to `tomato:dispatch:events`, and marks rows published.
  2. **Stream consumer:** Reads new messages with `XREADGROUP`, recovers idle pending messages via paginated `XCLAIM`, calls `DispatchService.handleStreamEvent`, and acknowledges only after successful handling (at-least-once delivery).
  3. **Expiry sweeper:** Expires `PENDING` offers past their `30s` TTL in bounded batches, releases reserved capacity, and durably requeues dispatch outbox work for reassignment.
  4. **Recovery sweeper:** Scans bounded batches of `READY` + `SUCCEEDED` orders without an active assignment or pending offer when at least one eligible rider is available, preventing permanently stranded orders.
- **Dispatch eligibility & locking:** Selects the nearest available, online rider (location updated within `60s`) within `DISPATCH_MAX_RADIUS_METERS` with remaining capacity (`active_assignments + reserved_offers < capacity`). Row locking order (`order → offer → rider`) prevents double assignment and capacity overflow.
- **SSE tracking & graceful shutdown:** `GET /api/orders/{id}/track` streams named `order-tracking` events (`text/event-stream`) from committed state after authorization, emits `X-Accel-Buffering: no`, and retains Spring Security's `Cache-Control: no-cache, no-store, max-age=0, must-revalidate`. `OrderTrackingBroadcaster` caps streams at `50` subscribers per order (`300s` timeout) and implements `SmartLifecycle` at phase `WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE + 1` (`2147482624`) plus `DisposableBean` so active streams complete cleanly before Tomcat stops.
- **Authentication, RBAC & standardized errors:** Stateless HS256 Bearer JWTs with BCrypt password hashing and role-based `@PreAuthorize` checks (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`). `OrderStatusService` enforces role-target authorization before its idempotent same-status short-circuit. `GlobalExceptionHandler` returns a consistent `ApiError` JSON envelope for `ApiException`, validation/type-mismatch/missing-param-or-header/malformed-JSON (`400 VALIDATION_ERROR`), `NoResourceFoundException` (`404 NOT_FOUND`), `HttpRequestMethodNotSupportedException` (`405 METHOD_NOT_ALLOWED`), `HttpMediaTypeNotSupportedException` (`415 UNSUPPORTED_MEDIA_TYPE`), `AccessDeniedException` (`403 FORBIDDEN`), and a safe fallback (`500 INTERNAL_ERROR`).

### Key Limitations & Trade-offs

- **Single-instance SSE state:** `OrderTrackingBroadcaster` stores subscribers in memory. Deploy a single application replica unless a cross-instance pub/sub fan-out layer is added.
- **At-least-once dispatch delivery:** Outbox publishing and stream consumption are at-least-once; idempotent database guards prevent duplicate offers and assignments.
- **Private plaintext Redis client:** `RedisConfiguration` configures standalone host, port, database, timeout, and optional password without TLS or ACL username support. Managed Redis endpoints requiring `rediss://` TLS or custom usernames need configuration updates.
- **No SSE keep-alive heartbeat:** Silent streams rely on the `300s` `SseEmitter` timeout and proxy settings; no periodic `: ping` comment is emitted.
- **Fixed runtime constants:** Offer TTL (`30s`), rider online freshness (`60s`), and stream key (`tomato:dispatch:events`) are defined in code rather than environment variables.
- **Currency & ETA:** Currency is `INR` only (`V7`). No fabricated ETA is emitted in SSE tracking payloads.
- **Rider rejection HTTP route:** Offer rejection and capacity release exist in `DispatchService.rejectOffer(...)`; no public HTTP endpoint is exposed for explicit rider rejection.
- **External API casing:** `POST /api/orders` and `GET /api/orders/{id}` use camelCase (`orderId`, `totalAmount`); the external assignment brief is not stored in this repository.

## Tech Stack & Trade-offs

| Component | Technology & Version | Notes / Trade-off |
| --- | --- | --- |
| Language & Runtime | Java `21` | Immutable records, modern switch/stream APIs, Eclipse Temurin 21 in Docker |
| Framework | Spring Boot `3.5.16` | Web, Security, Validation, JDBC, Data Redis, Actuator |
| Database | PostgreSQL `16` | ACID transactions, `FOR UPDATE SKIP LOCKED`, partial indexes, `NUMERIC(12,2)` |
| Migrations | Flyway (`flyway-core`, `flyway-database-postgresql`) | Versioned, strict forward-only SQL migrations (`V1`–`V10`) |
| Persistence | Spring JDBC (`JdbcTemplate`, HikariCP) | Explicit SQL, locking order, and conflict handling over ORM magic |
| Messaging | Redis `7` (Lettuce) | Redis Streams consumer groups with `XREADGROUP` / `XCLAIM`; Redis repositories disabled |
| Security & Auth | Spring Security, BCrypt, Nimbus JOSE+JWT `10.11.1` | Stateless HS256 JWT; requires `>= 32`-byte `JWT_SECRET` |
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
| `REDIS_HOST` | **Required** (empty default) | Redis hostname. |
| `REDIS_PORT` | **Required** (`0` fails validation) | Redis port (`1`–`65535`). |
| `REDIS_DATABASE` | Optional (`0`) | Redis database index (`>= 0`). |
| `REDIS_TIMEOUT_SECONDS` | **Required** (`0` fails validation) | Socket and command timeout in seconds (e.g., `5`). |
| `REDIS_PASSWORD` | Optional (blank allowed) | Redis password; recommended in non-local environments. |
| `JWT_SECRET` | **Required** (empty default) | HS256 signing secret (at least 32 UTF-8 bytes). |
| `JWT_EXPIRATION_SECONDS` | Optional (`3600`) | Access token lifetime in seconds. |
| `PAYMENT_WEBHOOK_SECRET` | **Required** (empty default) | HMAC-SHA256 webhook verification secret. |
| `PAYMENT_WEBHOOK_TOLERANCE_SECONDS` | Optional (`300`) | Allowed webhook timestamp skew in seconds. |
| `DISPATCH_MAX_RADIUS_METERS` | Optional (`10000`) | Maximum rider search radius in meters. |
| `EVAL_ACTORS_ENABLED` | Optional (`false`) | Enables `POST /api/eval/actors`. Keep `false` in production. |
| `WORKERS_ENABLED` | Optional (`false`; `true` in Compose) | Enables `DispatchWorkerScheduler`. |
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
| `GEMINI_API_KEY` | Optional (empty default) | Optional for application startup; required for live `POST /api/support/ask` Gemini calls. Configure via the Render dashboard (`sync: false`) — never commit it to Git. When absent/blank, support returns `503 SUPPORT_AI_UNAVAILABLE`. |
| `SUPPORT_AI_BASE_URL` | Optional (`https://generativelanguage.googleapis.com`) | Gemini REST API base URL. |
| `SUPPORT_AI_MODEL` | Optional (`gemini-3.5-flash-lite`) | Gemini model name for grounded tool-calling support. |
| `SUPPORT_AI_TIMEOUT_SECONDS` | Optional (`15`) | Connect and read timeout for Gemini support requests. |

Docker Compose also accepts optional `POSTGRES_DB` (default `tomatolive`) and `APP_PORT` (default `8080`).

### Free-Tier Deployment Blueprint (Render + Neon)

`render.yaml` defines a strictly free-tier Render Blueprint (`plan: free` only) pairing a Docker web service (`tomato-live-backend`) with a private Render Key Value instance (`tomato-live-redis`, `maxmemoryPolicy: noeviction`, `ipAllowList: []`) and an external Neon Free PostgreSQL database:

- **Manual dashboard values required (`sync: false`):** set `DB_URL` to your Neon **direct** (non-pooled) JDBC URL with `?sslmode=require` so Flyway migrations run cleanly, plus `DB_USERNAME`, `DB_PASSWORD`, and `PAYMENT_WEBHOOK_SECRET`. `GEMINI_API_KEY` is also declared with `sync: false` and is optional for startup (required only for live `POST /api/support/ask` responses; omit to keep support failing closed with `503 SUPPORT_AI_UNAVAILABLE`). Never commit secrets to the repository.
- **Auto-wired values:** `JWT_SECRET` uses `generateValue: true` (256-bit Base64); `REDIS_HOST` and `REDIS_PORT` bind from `tomato-live-redis` over Render's private network (`REDIS_PASSWORD` stays blank by default); `SERVER_PORT` is omitted so Render's injected `PORT` applies automatically.
- **Region alignment:** choose the Render region nearest to your existing Neon project when importing the Blueprint (Render defaults to `oregon`). Both Render services must share the same region for private networking.
- **Free-tier operating constraints:** Render Free Web Services sleep after `15` minutes without inbound traffic (`~1 min` cold start), and Render Free Key Value (`25 MB` RAM, `50` connections, Valkey 8) has no disk persistence. Do **not** add external uptime pingers to keep Render awake 24/7, because active background workers poll PostgreSQL continuously and would prevent Neon's `5`-minute autosuspend (risking exhaustion of Neon's `100` CU-hours/month allowance). After a Key Value restart or wipe, `DispatchStreamConsumer` recreates the stream/group via `MKSTREAM`, and `DispatchWorkerScheduler`'s recovery sweep requeues undispatched `READY` + `SUCCEEDED` orders from PostgreSQL.

## How to Run Tests

### Default suite (no Docker required)

PostgreSQL, Redis, and load integration tests skip automatically when their opt-in environment variables are unset.

```powershell
.\mvnw.cmd test
```

```bash
./mvnw test
```

Latest verified result on `0b0fa77`: **`412/412` passing** (`0` failures, `0` errors, `0` skipped).

### Focused test classes

```powershell
.\mvnw.cmd test "-Dtest=GlobalExceptionHandlerTest,OrderRequestValidationTest"
```

```bash
./mvnw test -Dtest=GlobalExceptionHandlerTest,OrderRequestValidationTest
```

### Opt-in PostgreSQL 16 & Redis 7 integration tests

Point these variables at **disposable loopback** test instances (safety guards reject non-loopback hosts or unexpected database names; use database `tomato_live_test`):

- PostgreSQL (`@Tag("postgres")`): `TEST_DB_URL` (`jdbc:postgresql://127.0.0.1:<port>/tomato_live_test`), `TEST_DB_USERNAME`, `TEST_DB_PASSWORD`
- Redis (`@Tag("redis")`): `TEST_REDIS_HOST` (`127.0.0.1`), `TEST_REDIS_PORT`, `TEST_REDIS_DATABASE`, `TEST_REDIS_TIMEOUT_SECONDS`, `TEST_REDIS_PASSWORD`

```powershell
.\mvnw.cmd test "-Dtest=OrderReadinessPostgresIT,OrderStatusAndQueryPostgresIT,OrderTrackingSsePostgresIT,RestaurantMenuPostgresIT"
```

Latest targeted PG/Redis integration runs verified:
- `OrderReadinessPostgresIT` (`17/17`), `OrderStatusAndQueryPostgresIT` (`7/7`), `OrderStatusAndQueryContractTest` (`8/8`), `OrderTrackingSsePostgresIT` (`5/5`), `OpenApiDocumentationContractTest` (`4/4`), `EvaluatorJourneyPostgresIT` (`1/1`) → `42/42` passing (Cycle 50).
- `RestaurantMenuPostgresIT` (`4/4`), `RestaurantMenuContractTest` (`2/2`), `OrderCreationPostgresIT` (`6/6`), `EvaluatorActorBootstrapPostgresIT` (`14/14`) → passing (Cycle 49).
- **Test-isolation caveat:** Running all 12+ `@SpringBootTest` PostgreSQL/Redis classes together in one JVM can exceed PostgreSQL's default `max_connections = 100` across cached HikariCP pools and let `DispatchWorkerStartupIT`'s cached scheduler race `DispatchRecoveryObservedIT`'s Mockito spy. Run those suites in smaller groups or individually (both pass in isolation).

### Opt-in dispatch load test (`DispatchLoadIT`)

Exercises 100 riders (capacity `2`), 300 orders over a `120s` window against disposable loopback PostgreSQL 16 and Redis 7 when `TEST_LOAD_ENABLED=true` is set alongside `TEST_DB_*` and `TEST_REDIS_*`:

```powershell
.\mvnw.cmd test "-Dtest=DispatchLoadIT"
```

Writes a JSON report to `target/load-reports/dispatch-load-report.json` (gitignored). Last recorded run (Cycle 45, prior to Cycles 47–50): `300/300` orders submitted and delivered in `120.08 s`, `overallPassed: true`.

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
| `POST` | `/api/orders/{orderId}/ready` | `RESTAURANT` (owner) | Path `orderId` | `200`: `orderId`, `status`, `paymentStatus` | `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND`, `409 INVALID_ORDER_TRANSITION` |

### Order Creation & Retrieval

| Method | Path | Auth / Role | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/orders` | `CUSTOMER` | Header `Idempotency-Key`; body: `restaurantId`, `deliveryLatitude`, `deliveryLongitude`, `items[]` (`1`–`50` items; `menuItemId`, `quantity` `1`–`100`) | `201`: `orderId`, `customerId`, `restaurantId`, `status`, `paymentStatus`, `totalAmount`, `deliveryLatitude`, `deliveryLongitude`, `items[]`, `createdAt` | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 MENU_ITEM_NOT_FOUND`, `409 MENU_ITEM_UNAVAILABLE` / `IDEMPOTENCY_KEY_CONFLICT` |
| `GET` | `/api/orders/{id}` | Owning `CUSTOMER`, owning `RESTAURANT`, assigned `RIDER`, or `ADMIN` | Path `id` | `200`: same `OrderResponse` shape as `POST /api/orders` (`orderId`, `totalAmount`, etc.) | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND` |

### Order Status Updates

| Method | Path | Auth / Role | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/orders/{id}/status` | `RESTAURANT` (owner: `ACCEPTED`, `READY`, `CANCELLED`) or assigned `RIDER` (`PICKED_UP`, `DELIVERED`) | `{"status":"ACCEPTED"}` (valid enum: `PLACED`, `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED`) | `200`: `orderId`, `status`, `paymentStatus` | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND`, `409 INVALID_ORDER_TRANSITION` |

### Payment Webhook

| Method | Path | Auth | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/payments/webhook` | HMAC-SHA256 (`X-Signature` or `Stripe-Signature`: `t=<unix>,v1=<hex>`) | Nested format: `{"id":"...","type":"payment.succeeded","data":{"order_id":"...","amount":150.00}}` (or flat format). Supports `payment.succeeded` and `payment.failed`. | `200` (empty body; duplicate identical replays are idempotent) | `400 INVALID_WEBHOOK_EVENT`, `401 INVALID_WEBHOOK_SIGNATURE`, `404 ORDER_NOT_FOUND`, `409 PAYMENT_AMOUNT_MISMATCH` / `PAYMENT_CURRENCY_MISMATCH` / `PAYMENT_STATE_CONFLICT` / `ORDER_CANCELLED` / `WEBHOOK_EVENT_CONFLICT` |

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
| `GET` | `/api/orders/{id}/track` | Owning `CUSTOMER`, owning `RESTAURANT`, assigned `RIDER`, or `ADMIN` | `200` `text/event-stream` (`X-Accel-Buffering: no`, `Cache-Control: no-cache, no-store, max-age=0, must-revalidate`), named event `order-tracking`: `order_id`, `status`, `rider_id`, `rider_lat`, `rider_lng`, `location_updated_at` (rider fields are `null` until assigned) | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND`, `429 TOO_MANY_SUBSCRIBERS`, `503 SERVICE_SHUTTING_DOWN` |

Order tracking is implemented strictly via SSE (no WebSocket endpoint exists).

### AI Order Support

| Method | Path | Auth / Role | Request | Response | Key Errors |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/support/ask` | `CUSTOMER` (owner only) | `{"orderId":"<uuid>","question":"Why is my order late?"}` (`question` max `500` chars) | `200`: `orderId`, `answer`, `delayReason`, `evidence[]`, `etaAvailable` (`false` until ETA is implemented) | `400 VALIDATION_ERROR`, `401`, `403 FORBIDDEN`, `404 ORDER_NOT_FOUND`, `503 SUPPORT_AI_UNAVAILABLE` |

`POST /api/support/ask` uses Gemini function/tool calling over four read-only order-scoped tools (`getOrderInformation`, `getRiderAssignmentAndLocation`, `getDispatchInformation`, `getDelayClassificationFacts`) paired with deterministic backend delay classification (`NO_RIDER_ASSIGNED`, `DISPATCH_RETRIES`, `RIDER_LOCATION_STALE`, `RESTAURANT_PREPARATION_DELAY`, `PAYMENT_PENDING`, `NO_DELAY_DETECTED`, `INSUFFICIENT_DATA`). Stale rider coordinates (`> 60s`) are omitted. When `GEMINI_API_KEY` is unset or the provider times out/errors, the endpoint returns `503 SUPPORT_AI_UNAVAILABLE` instead of fabricating an answer. Automated tests verify this contract against deterministic mocked HTTP responses (including `thoughtSignature` preservation); live Gemini API verification has not yet been performed.

### Evaluator Actor Bootstrap & Operations

| Method | Path | Auth | Request / Behavior | Response |
| --- | --- | --- | --- | --- |
| `POST` | `/api/eval/actors` | Public only when `EVAL_ACTORS_ENABLED=true` (disabled by default) | `riders` (`0`–`50`), `restaurants` (`0`–`50`), `customers` (`0`–`50`), `near` (`lat`, `lng`), `rider_capacity` (`1`–`2`) | `201`: `riders[]`, `restaurants[]`, `customers[]` (each: `id`, `user_id`, `token`) |
| `GET` | `/actuator/health` | Public | Readiness probe | `200`: `{"status":"UP"}` |
| `GET` | `/docs` | Public | Interactive Swagger UI | Redirects / serves Swagger UI |
| `GET` | `/v3/api-docs` | Public | OpenAPI 3 JSON specification | `200` JSON |

## Demo Credentials / Live URL

- **Live URL:** Not deployed yet. Hosting provisioning is pending a paid plan (free database/Redis/web tiers do not satisfy persistence and continuous-uptime requirements).
- **Static demo credentials:** None are committed or hardcoded. Register standard customers via `POST /api/auth/register` and sign in via `POST /api/auth/login`.
- **Dynamic local/evaluation actors:** When `EVAL_ACTORS_ENABLED=true` is set in an isolated environment, create fresh riders, restaurants, and customers with ready-to-use Bearer JWTs in one call:

```bash
curl -s -X POST http://localhost:8080/api/eval/actors \
  -H 'Content-Type: application/json' \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":17.385,"lng":78.4867},"rider_capacity":2}'
```

Each bootstrapped restaurant is transactionally seeded with available menu items (`Classic Dosa` at `150.00` INR and `Filter Coffee` at `60.00` INR), discoverable via `GET /api/restaurants/{id}/menu` using any returned actor token. Keep `EVAL_ACTORS_ENABLED=false` outside isolated evaluation environments.
