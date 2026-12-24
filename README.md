# Tomato Live

Backend service for food-order creation, HMAC-verified payment webhooks, transactional outbox dispatch over Redis Streams, rider offer acceptance, and live order tracking via Server-Sent Events (SSE).

## Overview & Tech Stack

- **Language / Runtime:** Java 21
- **Framework:** Spring Boot 3.5.16 (Web, Security, Validation, JDBC, Data Redis, Actuator)
- **Database:** PostgreSQL 16 with Flyway migrations (`V1`–`V9`)
- **Messaging:** Redis 7 (Lettuce client, Redis Streams consumer groups)
- **Auth:** Stateless HS256 JWT via Nimbus JOSE+JWT (`10.11.1`), BCrypt password hashing
- **API Docs:** OpenAPI 3 / Swagger UI via springdoc-openapi (`2.8.17`) at `/docs` and `/v3/api-docs`

## Architecture

```mermaid
flowchart LR
    Client["Customer / Restaurant / Rider"] -->|JWT Bearer| API["Spring Boot REST API"]
    Pay["Payment Provider"] -->|X-Signature / Stripe-Signature| API
    API -->|Transactional JDBC| PG[("PostgreSQL 16")]
    PG -->|Outbox rows| Pub["OutboxDispatchPublisher"]
    Pub -->|XADD tomato:dispatch:events| Redis[("Redis 7 Streams")]
    Redis -->|XREADGROUP / XCLAIM| Con["DispatchStreamConsumer"]
    Con --> Dispatch["DispatchService"]
    Dispatch -->|Offers & Assignments| PG
    API -->|SSE order-tracking| SSE["OrderTrackingBroadcaster"]
```

### Data Model (Flyway `V1`–`V9`)

| Migration | Purpose |
| --- | --- |
| `V1__create_identity_schema.sql` | `users`, `customers`, `restaurants`, `riders` |
| `V2__create_order_schema.sql` | `orders`, `order_items`, `order_status_history` |
| `V3__create_payment_schema.sql` | `payments`, `payment_webhook_events` |
| `V4__create_dispatch_schema.sql` | `dispatch_offers`, `rider_assignments`, `outbox_events` |
| `V5__create_menu_schema.sql` | `menu_items` |
| `V6__reject_nan_menu_item_price.sql` | Bounded non-NaN check on `menu_items.price` |
| `V7__add_order_currency.sql` | `orders.currency` (`INR` only) |
| `V8__add_outbox_stream_record_id_and_lock_token.sql` | Lease fencing columns (`stream_record_id`, `lock_token`) and stale-lease index |
| `V9__add_rider_location.sql` | Nullable rider coordinates (`last_latitude`, `last_longitude`, `location_updated_at`) with range/NaN checks |

## Quick Start

### Docker Compose

Copy `.env.example` to `.env`, replace the placeholder values with strong secrets (`JWT_SECRET` at least 32 bytes, `DB_PASSWORD`, `REDIS_PASSWORD`, `PAYMENT_WEBHOOK_SECRET`), and start the stack:

```bash
cp .env.example .env
docker compose up -d --build
```

- Postgres and Redis start with health checks and persistent volumes.
- The `app` container waits for both dependencies, runs Flyway migrations `V1`–`V9` automatically on startup, and defaults `WORKERS_ENABLED=true` for single-instance background dispatch.
- Set `EVAL_ACTORS_ENABLED=true` only in isolated evaluation environments. It defaults to `false`.
- Verify readiness at `http://localhost:8080/actuator/health` and interactive docs at `http://localhost:8080/docs`.

### Local Development

Start PostgreSQL 16 and Redis 7, export the environment variables from `.env.example`, and run:

```powershell
.\mvnw.cmd spring-boot:run
```

On Linux/macOS:

```bash
./mvnw spring-boot:run
```

## Configuration

Every key in `.env.example` maps directly to a binding in `src/main/resources/application.yml`:

| Variable | Required / Default | Notes |
| --- | --- | --- |
| `PORT` / `SERVER_PORT` | `8080` | `PORT` takes precedence over `SERVER_PORT`. |
| `DB_URL` | Required | JDBC URL for PostgreSQL 16. |
| `DB_USERNAME` | Required | PostgreSQL username. |
| `DB_PASSWORD` | Required (empty default) | Must be supplied at runtime. |
| `REDIS_HOST` | Required | Redis hostname. |
| `REDIS_PORT` | Required (`0` default fails validation) | Port `1`–`65535`. |
| `REDIS_DATABASE` | `0` | Redis DB index. |
| `REDIS_TIMEOUT_SECONDS` | Required (`0` default fails validation) | Socket and command timeout in seconds (e.g. `5`). |
| `REDIS_PASSWORD` | Optional | Leave blank for unauthenticated local Redis; password-protected Redis recommended. |
| `JWT_SECRET` | Required (empty default) | Minimum 32 bytes for HS256 signing. |
| `JWT_EXPIRATION_SECONDS` | `3600` | Access token lifetime. |
| `PAYMENT_WEBHOOK_SECRET` | Required (empty default) | HMAC-SHA256 secret for webhook verification. |
| `PAYMENT_WEBHOOK_TOLERANCE_SECONDS` | `300` | Allowed clock skew for webhook timestamp `t`. |
| `DISPATCH_MAX_RADIUS_METERS` | `10000` | Maximum rider search radius in meters. |
| `EVAL_ACTORS_ENABLED` | `false` | Gates `POST /api/eval/actors`. Keep `false` in production. |
| `WORKERS_ENABLED` | `false` (`true` in Compose) | Enables `DispatchWorkerScheduler` (outbox publisher, stream consumer, expiry sweeper). |
| `WORKERS_ID` | `tomato-worker-1` | Outbox lease owner identifier. |
| `DISPATCH_CONSUMER_GROUP` | `tomato-dispatch-workers` | Redis Streams consumer group name. |
| `DISPATCH_CONSUMER_NAME` | `worker-1` | Redis Streams consumer name. |
| `WORKERS_OUTBOX_BATCH_SIZE` | `25` | Max outbox rows claimed per poll. |
| `WORKERS_OUTBOX_LEASE_DURATION` | `30s` | Outbox claim lease duration. |
| `WORKERS_OUTBOX_RETRY_DELAY` | `5s` | Backoff after transient publish failure. |
| `WORKERS_OUTBOX_POLL_INTERVAL` | `1s` | Outbox poll interval. |
| `WORKERS_STREAM_BATCH_SIZE` | `10` | Max Redis Stream messages processed per poll. |
| `WORKERS_STREAM_BLOCK_TIMEOUT` | `0s` | Bounded `XREADGROUP` block timeout. |
| `WORKERS_STREAM_MIN_IDLE_TIME` | `60s` | Minimum pending idle time before `XCLAIM` recovery. |
| `WORKERS_STREAM_POLL_INTERVAL` | `1s` | Stream consumer poll interval. |
| `WORKERS_EXPIRY_BATCH_SIZE` | `100` | Max expired offers processed per sweep. |
| `WORKERS_EXPIRY_POLL_INTERVAL` | `5s` | Expired-offer sweep interval. |

Docker Compose also supports optional `POSTGRES_DB` (default `tomatolive`) and `APP_PORT` (default `8080`) for container wiring.

### Fixed Runtime Constants

These values are currently defined in code rather than environment variables:

- **Offer TTL:** `30s` (`DispatchService.OFFER_TTL`)
- **Rider online freshness window:** `60s` (`RiderStateService.ONLINE_THRESHOLD`)
- **Dispatch Redis Stream key:** `tomato:dispatch:events` (`RedisStreamConstants.DISPATCH_STREAM_KEY`)

## API Endpoints & Documentation

- **Interactive Swagger UI:** `GET /docs`
- **OpenAPI JSON:** `GET /v3/api-docs`
- **Health Check:** `GET /actuator/health` (returns status only; details hidden)

### Core & Evaluator Routes

| Method | Path | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/auth/register` | Public | Register a customer account. |
| `POST` | `/api/auth/login` | Public | Authenticate with email/password and obtain HS256 Bearer JWT. |
| `POST` | `/api/eval/actors` | Public when `EVAL_ACTORS_ENABLED=true` | Create isolated test riders, restaurants (with default menu items), and customers with JWTs. Disabled by default. |
| `POST` | `/api/orders` | `CUSTOMER` | Create an order using server-side menu prices and `Idempotency-Key`. |
| `GET` | `/api/orders/{id}` | Owner / assigned rider / `ADMIN` | Retrieve order state. |
| `POST` | `/api/orders/{id}/status` | Restaurant / assigned rider | Transition status (`PLACED` → `ACCEPTED` / `READY` / `CANCELLED`, `READY` → `PICKED_UP` → `DELIVERED`). |
| `POST` | `/api/orders/{orderId}/ready` | `RESTAURANT` | Transition an owned order to `READY`. |
| `GET` | `/api/orders/{id}/track` | Owner / assigned rider / `ADMIN` | Stream live updates over SSE (`text/event-stream`). |
| `POST` | `/api/payments/webhook` | HMAC signature | Verify and persist `payment.succeeded` / `payment.failed` events. |
| `PUT` | `/api/riders/me/availability` | `RIDER` | Update authenticated rider availability. |
| `PUT` | `/api/riders/me/location` | `RIDER` | Update authenticated rider location. |
| `POST` | `/api/riders/{id}/location` | `RIDER` (own ID only) | Update rider coordinates with `{"lat": ..., "lng": ...}`. |
| `GET` | `/api/riders/{id}/offers` | `RIDER` (own ID only) | List pending dispatch offers for the rider. |
| `POST` | `/api/riders/{id}/offers/{offerId}/accept` | `RIDER` (own ID only) | Accept an active dispatch offer and assign the order. |

### Evaluator Bootstrap & Login

When `EVAL_ACTORS_ENABLED=true`, bootstrap isolated actors and receive ready-to-use Bearer JWTs:

```bash
curl -s -X POST http://localhost:8080/api/eval/actors \
  -H 'Content-Type: application/json' \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":17.385,"lng":78.4867},"rider_capacity":2}'
```

Each bootstrapped restaurant is transactionally seeded with available menu items (`Classic Dosa` at `150.00` INR and `Filter Coffee` at `60.00` INR) so `POST /api/orders` works immediately. Standard users can also authenticate with `POST /api/auth/login` using `{ "email": "...", "password": "..." }`.

### Payment Webhook Signing

`POST /api/payments/webhook` verifies the exact raw request body using HMAC-SHA256 with `PAYMENT_WEBHOOK_SECRET` before JSON parsing. Both `X-Signature` and `Stripe-Signature` headers are supported:

```
X-Signature: t=<unix-epoch-seconds>,v1=<hex-hmac-sha256>
```

The signed message is `<t>.<exact-raw-request-body>`. Supported payloads include the nested evaluator format:

```json
{
  "id": "evt_123",
  "type": "payment.succeeded",
  "data": {
    "order_id": "00000000-0000-0000-0000-000000000000",
    "amount": 150.00
  }
}
```

### SSE Order Tracking

`GET /api/orders/{id}/track` emits named `order-tracking` events (`text/event-stream`):

```json
{
  "order_id": "00000000-0000-0000-0000-000000000000",
  "status": "READY",
  "rider_id": "00000000-0000-0000-0000-000000000000",
  "rider_lat": 17.392,
  "rider_lng": 78.492,
  "location_updated_at": "2026-12-24T18:30:00Z"
}
```

Rider fields are `null` until a rider is assigned. On application shutdown, `OrderTrackingBroadcaster` completes active emitters cleanly via `DisposableBean`.

### Background Dispatch Semantics

Dispatch begins only after **both** payment status is `SUCCEEDED` and order status is `READY`. When both hold, `ORDER_READY_FOR_DISPATCH` is written to `outbox_events` in the same PostgreSQL transaction. When `WORKERS_ENABLED=true`, `DispatchWorkerScheduler` runs three non-overlapping tasks:

1. **Outbox publisher:** Claims eligible rows with `FOR UPDATE SKIP LOCKED` and per-claim UUID `lock_token` fencing, publishes to `tomato:dispatch:events`, and marks rows published.
2. **Stream consumer:** Reads new messages with `XREADGROUP`, recovers idle pending messages with paginated `XCLAIM`, executes `DispatchService.handleStreamEvent`, and acknowledges only after successful processing (at-least-once).
3. **Expiry sweeper:** Processes expired `PENDING` offers in bounded batches, releases reserved capacity, and durably requeues dispatch outbox work for reassignment.

## Testing

Default suite (no Docker required; PostgreSQL and Redis integration tests skip automatically when env vars are unset):

```powershell
.\mvnw.cmd test
```

Opt-in PostgreSQL and Redis integration tests require disposable loopback instances and these environment variables:

- PostgreSQL (`@Tag("postgres")`): `TEST_DB_URL` (`jdbc:postgresql://127.0.0.1:<port>/tomato_live_test`), `TEST_DB_USERNAME`, `TEST_DB_PASSWORD`
- Redis (`@Tag("redis")`): `TEST_REDIS_HOST` (`127.0.0.1`), `TEST_REDIS_PORT`, `TEST_REDIS_DATABASE`, `TEST_REDIS_TIMEOUT_SECONDS`, `TEST_REDIS_PASSWORD`

Run a targeted IT:

```powershell
.\mvnw.cmd test -Dtest=EvaluatorJourneyPostgresIT
```

## Current Status & Limitations

- **Currency:** INR only (enforced by `V7__add_order_currency.sql`).
- **ETA:** Not computed or emitted in SSE payloads; no fabricated ETA is returned.
- **SSE delivery:** In-memory per application instance (`OrderTrackingBroadcaster`). Horizontal multi-instance SSE fan-out is not implemented.
- **Rider offer rejection endpoint:** Service-level offer rejection and expiry reassignment are implemented; no public HTTP endpoint for explicit rider rejection is exposed.
- **Offline packaging:** Building the executable JAR requires cached `spring-boot-buildpack-platform` / `spring-boot-loader-tools` artifacts or network access to Maven Central during `docker build`.
- **Public deployment:** Not deployed to a public URL yet; Docker Compose and container build configuration are provided for deployment.

## AI Usage Log

This repository was developed iteratively using AI-assisted strict TDD (`RED -> GREEN -> REFACTOR`) across Cycles 1–40 covering identity/JWT/RBAC, order creation and idempotency, HMAC payment webhook verification and persistence, transactional outbox, Redis Streams producer/consumer, rider location/availability, dispatch offers and concurrency, background worker orchestration, evaluator bootstrap, SSE tracking, OpenAPI documentation, and deployment readiness. All production logic and contracts were verified by automated unit, contract, and disposable PostgreSQL/Redis integration tests.
