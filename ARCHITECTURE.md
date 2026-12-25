# Tomato Live Architecture

This document describes the implemented backend architecture of Tomato Live as of commit `f5919b8`. All diagrams, table schemas, formulas, and constraints reflect the actual source code and Flyway migrations (`V1`–`V10`).

## 1. System Overview

Tomato Live is a modular Spring Boot monolith built with **Java 21** and **Spring Boot 3.5.16**, organized by domain package (`auth`, `customer`, `restaurant`, `order`, `payment`, `rider`, `dispatch`, `support`, `eval`, `shared`):

- **Persistent source of truth:** **PostgreSQL 16** accessed via parameterized Spring JDBC (`JdbcTemplate` / HikariCP) with forward-only Flyway migrations (`V1`–`V10`).
- **Asynchronous dispatch messaging:** **Redis 7 / Valkey 8 Streams** (`tomato:dispatch:events`) using Lettuce with consumer groups (`XREADGROUP` / `XCLAIM`). Spring Data Redis repositories are disabled (`spring.data.redis.repositories.enabled: false`).
- **Authentication & authorization:** Stateless HS256 Bearer JWT (`Nimbus JOSE+JWT 10.11.1`) with BCrypt password hashing and `@PreAuthorize` role enforcement (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`).
- **Live tracking & ETA:** **Server-Sent Events (SSE)** at `GET /api/orders/{id}/track` powered by `OrderTrackingBroadcaster` and a shared deterministic `EtaCalculator`.
- **Grounded AI customer support:** **Gemini native REST function calling** (`gemini-3.5-flash-lite` default via Spring `RestClient` + Jackson `ObjectMapper`) over four read-only, order-scoped tools paired with deterministic delay classification (`DelayClassifier`) and backend-calculated ETA (`EtaCalculator`).

## 2. Architecture Diagram

```mermaid
flowchart LR
    Actors["Customer / Restaurant / Rider / Admin"] -->|Bearer JWT| API["API & JWT Auth Layer"]
    Webhook["Payment Provider"] -->|X-Signature / Stripe-Signature| API

    API --> Services["Order, Payment, Location & Status Services"]
    Services -->|ACID JDBC + Outbox Write| PG[("PostgreSQL 16 & Outbox")]
    PG -->|FOR UPDATE SKIP LOCKED| Pub["OutboxDispatchPublisher"]
    Pub -->|XADD tomato:dispatch:events| Stream[("Redis 7 / Valkey Streams")]
    Stream -->|XREADGROUP / XCLAIM| Worker["Async Dispatch Worker"]
    Worker --> Offers["DispatchService: Offers & Assignments"]
    Offers -->|order -> offer -> rider locks| PG

    PG -->|Committed snapshots| SSE["OrderTrackingBroadcaster (SSE + ETA)"]
    PG -->|Read-only facts| Support["SupportService + DelayClassifier + ETA"]
    Support -->|Native tool calling| Gemini["Gemini API (gemini-3.5-flash-lite)"]

    SSE -->|text/event-stream| Actors
    Support -->|Grounded answer + delayReason + ETA| Actors
```

## 3. Order and Payment Flow

1. **Idempotent order creation (`POST /api/orders`):**
   - Requires `CUSTOMER` role and an `Idempotency-Key` header (trimmed, max `255` characters).
   - Computes a canonical SHA-256 `request_fingerprint` and prices every line item server-side from `menu_items`.
   - Enforces uniqueness via `uq_orders_customer_idempotency (customer_id, idempotency_key)` and stores the serialized `response_snapshot` JSONB for exact replay on matching retries (`409 IDEMPOTENCY_KEY_CONFLICT` if the key is reused with a different payload).
2. **Payment webhook verification (`POST /api/payments/webhook`):**
   - Verifies HMAC-SHA256 over `<t>.<exact-raw-request-body>` using `MessageDigest.isEqual` **before** JSON parsing.
   - Accepts both `X-Signature` and `Stripe-Signature` headers (`t=<unix>,v1=<hex>`), rejects malformed/duplicate headers and timestamps outside `PAYMENT_WEBHOOK_TOLERANCE_SECONDS` (`300s` default).
   - Deduplicates events by `(provider, event_id)` in `payment_webhook_events` with `payload_sha256` validation, verifies order amount and currency (`INR`), and rejects `payment.succeeded` on `CANCELLED` orders (`409 ORDER_CANCELLED`) with full transactional rollback.
3. **Payment-success gating & state transitions (`OrderStatusService`):**
   - Allowed transitions:
     - `PLACED → ACCEPTED` (owner `RESTAURANT` **only** when `payment_status = SUCCEEDED`; otherwise `409 PAYMENT_REQUIRED`, including idempotent same-status checks)
     - `PLACED → CANCELLED` (owner `RESTAURANT`)
     - `ACCEPTED → READY` (owner `RESTAURANT`; `PLACED → READY` is rejected with `409 INVALID_ORDER_TRANSITION`)
     - `ACCEPTED → CANCELLED` (owner `RESTAURANT`)
     - `READY → PICKED_UP` (assigned `RIDER`)
     - `PICKED_UP → DELIVERED` (assigned `RIDER`; completes active assignment and decrements `riders.active_assignments`)
   - Ownership and role-target authorization execute **before** any idempotent same-status short-circuit.
   - Every transition appends a row to `order_status_history`.
4. **Transactional outbox (`outbox_events`):**
   - Dispatch starts **only** when both `orders.status = READY` and `orders.payment_status = SUCCEEDED`.
   - Whether payment succeeds before readiness or readiness happens before payment success, the completing transaction inserts at most one `ORDER_READY_FOR_DISPATCH` row into `outbox_events` (deduplicated by `uq_outbox_events_aggregate_event (aggregate_type, aggregate_id, event_type)`).
   - `ORDER_PAYMENT_SUCCEEDED` is persisted as a payment fact only and never triggers dispatch on its own.

## 4. Dispatch Architecture

Background orchestration runs inside `DispatchWorkerScheduler` (Spring `SmartLifecycle`, gated by `WORKERS_ENABLED`, default `false`, `true` in Compose and `render.yaml`) across four non-overlapping scheduled jobs:

1. **Outbox publishing (`OutboxDispatchPublisher`):**
   - Atomically claims eligible `PENDING` rows and expired `PROCESSING` rows using PostgreSQL `FOR UPDATE SKIP LOCKED`.
   - Assigns a unique per-claim UUID `lock_token` (`V8`) so stale workers cannot overwrite reclaimed leases.
   - Publishes messages to `tomato:dispatch:events` via `RedisStreamClient` (`XADD`) and persists `stream_record_id` and `PUBLISHED` state using fenced updates.
2. **Stream consumption (`DispatchStreamConsumer`):**
   - Ensures the consumer group exists idempotently via `MKSTREAM` (`0-0`).
   - Recovers idle pending messages (`WORKERS_STREAM_MIN_IDLE_TIME`, default `60s`) via paginated `XCLAIM` and reads new messages via `XREADGROUP`.
   - Acknowledges (`XACK`) messages only after `DispatchService.handleStreamEvent(...)` succeeds, providing **at-least-once** delivery.
3. **Nearest eligible rider selection (`DispatchRepository`):**
   - Evaluates riders in PostgreSQL where `available = TRUE`, `location_updated_at` is within the **60-second** online freshness window (`RiderStateService.ONLINE_THRESHOLD`), remaining capacity exists (`active_assignments + reserved_offers < capacity`), the rider has no previous offer for the same order, and straight-line Haversine distance to the restaurant is within `DISPATCH_MAX_RADIUS_METERS` (`10000 m` default).
   - Orders candidates by `distance_meters ASC, r.id ASC` and selects `LIMIT 1 ... FOR UPDATE OF r`.
4. **Offer expiry, retry & durable recovery:**
   - Each pending offer expires after **30 seconds** (`DispatchService.OFFER_TTL`).
   - A bounded expiry sweeper (`WORKERS_EXPIRY_BATCH_SIZE`, default `100`) marks expired `PENDING` offers `EXPIRED`, decrements `riders.reserved_offers`, and requeues dispatch work in `outbox_events`.
   - A bounded recovery sweeper (`WORKERS_RECOVERY_BATCH_SIZE`, default `100`) queries the `V10` partial index `idx_orders_ready_paid_updated_at` for `READY` + `SUCCEEDED` orders with no active assignment and no pending offer when at least one eligible rider exists, preventing stranded orders after transient rider unavailability or Valkey restarts.
5. **Concurrency protections & lock ordering:**
   - Database row locks follow the strict order **`order → offer → rider`** across dispatch, acceptance, rejection, and expiry transactions to prevent deadlocks, double assignments, and capacity overflows.
   - Database constraints enforce invariants as a final backstop: `uq_dispatch_offers_order_pending` (one pending offer per order), `uq_rider_assignments_order_active` (one active assignment per order), `chk_riders_capacity` (`capacity BETWEEN 1 AND 2`), and `chk_riders_capacity_limit` (`active_assignments + reserved_offers <= capacity`).
   - Idempotent checks guarantee duplicate stream deliveries and worker retries never create duplicate offers or assignments.

## 5. Location and ETA

- **Persisted location updates:** Riders submit coordinates via `POST /api/riders/{id}/location` (`lat`, `lng`) or `PUT /api/riders/me/location` (`latitude`, `longitude`). Updates validate finite geographic bounds (`[-90, 90]`, `[-180, 180]`), persist `last_latitude`, `last_longitude`, and server-generated `location_updated_at` in `riders` (`V9`), and trigger post-commit SSE broadcasts for active orders assigned to that rider.
- **No spatial index currently implemented:** Rider proximity queries compute Haversine distance directly in PostgreSQL SQL (`6371000.0 * 2.0 * asin(sqrt(...))`) against eligible `riders` rows. Neither PostGIS nor Redis GEO is currently implemented.
- **Deterministic ETA formula (`EtaCalculator`):**
  - Shared single implementation used by both SSE tracking (`OrderTrackingBroadcaster`) and AI support (`SupportService`).
  - Distance: straight-line Haversine distance in meters (`EARTH_RADIUS_METERS = 6,371,000.0`) from the assigned rider's fresh location to the order's persisted delivery destination (`orders.delivery_latitude`, `orders.delivery_longitude`).
  - Speed assumption: **`25.0 km/h`** average speed (`DEFAULT_AVERAGE_SPEED_KMH = 25.0`).
  - Rounding: `Math.ceil((distanceMeters / speedMetersPerSecond) / 60.0)` to whole minutes (any positive distance rounds up to at least `1` minute; exact `0.0 m` returns `available = true, etaMinutes = 0`).
- **Unavailable ETA rules:** Returns `EtaEstimate(false, null)` (never `0`) when:
  - Order status is `null`, `DELIVERED`, or `CANCELLED`.
  - No rider is assigned (`riderId == null`).
  - Rider location ping is missing, in the future (negative age), or stale (`> 60s`).
  - Any of the six coordinates (rider, restaurant, or delivery destination) is `null`, `NaN`, `Infinity`, or outside valid latitude/longitude bounds.
- **Limitations:** This is a straight-line distance estimate only — it is **not** a navigation-system ETA and does **not** model live traffic, road-network routing, turn delays, or restaurant preparation time.

## 6. Live Tracking (SSE)

- **Endpoint:** `GET /api/orders/{id}/track` (`text/event-stream`). No WebSocket endpoint exists.
- **Authorization & ownership:** Requires Bearer JWT. Access is limited to the owning `CUSTOMER`, owning `RESTAURANT`, assigned `RIDER`, or `ADMIN` via `OrderStatusService.authorizeOrderAccess(...)`.
- **Event contract:** Named event `order-tracking` carrying JSON fields:
  - `order_id`, `status`, `rider_id`, `rider_lat`, `rider_lng`, `location_updated_at`, `eta_minutes`, `eta_available`.
- **Update triggers:** Initial snapshot sent on subscription; post-commit broadcasts emitted on order status changes (`OrderStatusService`), offer acceptance (`DispatchService`), and assigned rider location pings (`RiderStateService`). Snapshots and ETA calculations execute **outside** broadcaster locks.
- **Proxy headers, limits & lifecycle:**
  - Sets `X-Accel-Buffering: no` and preserves Spring Security's `Cache-Control: no-cache, no-store, max-age=0, must-revalidate`.
  - Caps concurrent streams at **`50` subscribers per order** (`429 TOO_MANY_SUBSCRIBERS`) with a **`300s`** `SseEmitter` timeout.
  - `OrderTrackingBroadcaster` implements `SmartLifecycle` at phase `WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE + 1` (`2147482624`) plus `DisposableBean`, completing all active emitters and rejecting new subscriptions (`503 SERVICE_SHUTTING_DOWN`) before Tomcat begins graceful shutdown.

## 7. AI Support

- **Endpoint:** `POST /api/support/ask` (`CUSTOMER` role only; max question length `500` chars).
- **Ownership isolation:** `SupportService` resolves the caller's customer ID from the JWT and verifies `orders.customer_id` before issuing any external AI provider request (`404 ORDER_NOT_FOUND` / `403 FORBIDDEN`).
- **Four read-only, order-scoped tools (`OrderSupportTools`):**
  1. `getOrderInformation` — order status, payment status, timestamps, elapsed seconds.
  2. `getRiderAssignmentAndLocation` — assignment state and latest coordinates (coordinates omitted when missing or stale `> 60s`).
  3. `getDispatchInformation` — offer counts, retries, and latest offer timestamps.
  4. `getDelayClassificationFacts` — deterministic delay reason, evidence lines, `etaAvailable`, and `etaMinutes`.
- **Multi-turn Gemini function calling (`GeminiSupportClient`):**
  - Uses Spring `RestClient` + Jackson `ObjectMapper` calling `/v1beta/models/{model}:generateContent` (`gemini-3.5-flash-lite` default, `x-goog-api-key` header, `temperature = 0.0`, `MAX_TOOL_ROUNDS = 4`).
  - Preserves returned model `parts` verbatim (including `thoughtSignature`) across tool-call turns.
- **Deterministic grounding:**
  - `DelayClassifier` assigns one of `NO_RIDER_ASSIGNED` (`>= 2 min` `READY` paid unassigned), `DISPATCH_RETRIES`, `RIDER_LOCATION_STALE` (`> 60s` or missing ping), `RESTAURANT_PREPARATION_DELAY` (`>= 20 min` `PLACED`/`ACCEPTED`), `PAYMENT_PENDING`, `NO_DELAY_DETECTED`, or `INSUFFICIENT_DATA`.
  - ETA is computed solely by `EtaCalculator` on the backend; the system prompt instructs Gemini to report the exact `etaMinutes`, disclose the straight-line/average-speed limitation, never calculate or adjust ETA, and state ETA is unavailable when `etaAvailable=false`.
- **Fail-closed behavior & verification status:** Missing/blank `GEMINI_API_KEY`, HTTP errors, malformed responses, or timeouts return `503 SUPPORT_AI_UNAVAILABLE`. Automated tests verify the protocol with mocked loopback HTTP servers (including SSE ↔ AI support ETA parity); **live Gemini API verification remains outstanding**.

## 8. Database Model (`V1`–`V10`)

| Migration | Tables / Changes | Key Constraints & Indexes |
| --- | --- | --- |
| `V1__create_identity_schema.sql` | `users`, `customers`, `restaurants`, `riders` | `uq_users_email_lower`; role check (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`); unique `user_id` per profile; restaurant lat/lng range checks; `chk_riders_capacity` (`1..2`); `chk_riders_capacity_limit` (`active_assignments + reserved_offers <= capacity`) |
| `V2__create_order_schema.sql` | `orders`, `order_items`, `order_status_history` | `uq_orders_customer_idempotency (customer_id, idempotency_key)`; `response_snapshot JSONB`; status check (`PLACED`, `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED`); payment status check (`PENDING`, `SUCCEEDED`, `FAILED`); delivery lat/lng bounds; history FK & time index |
| `V3__create_payment_schema.sql` | `payments`, `payment_webhook_events` | Partial unique `uq_payments_order_succeeded`; `uq_payments_provider_reference`; `uq_payment_webhook_events_provider_event`; `payload_sha256` hex check; outcome check (`RECEIVED`, `PROCESSED`, `DUPLICATE`, `REJECTED`) |
| `V4__create_dispatch_schema.sql` | `dispatch_offers`, `rider_assignments`, `outbox_events` | Partial unique `uq_dispatch_offers_order_pending`; `chk_dispatch_offers_expiry_after_creation`; composite FK `(offer_id, order_id, rider_id)`; partial unique `uq_rider_assignments_order_active`; `uq_outbox_events_aggregate_event` |
| `V5__create_menu_schema.sql` | `menu_items` | FK to `restaurants`, `idx_menu_items_restaurant_id`, non-blank name, non-negative price |
| `V6__reject_nan_menu_item_price.sql` | `menu_items` | Tightens `chk_menu_items_price_non_negative` to `BETWEEN 0 AND 9999999999.99` (rejects PostgreSQL `NaN`) |
| `V7__add_order_currency.sql` | `orders` | Adds `currency CHAR(3) NOT NULL DEFAULT 'INR'` with `chk_orders_currency_inr` |
| `V8__add_outbox_stream_record_id_and_lock_token.sql` | `outbox_events` | Adds `stream_record_id`, `lock_token UUID`, `chk_outbox_events_processing_lock_token`, and partial index `idx_outbox_events_processing_locked_at` |
| `V9__add_rider_location.sql` | `riders` | Adds nullable `last_latitude`, `last_longitude`, `location_updated_at` with `chk_riders_location_all_or_none` and lat/lng range checks |
| `V10__add_dispatch_recovery_index.sql` | `orders` | Partial index `idx_orders_ready_paid_updated_at` on `(updated_at ASC, id ASC) WHERE status = 'READY' AND payment_status = 'SUCCEEDED'` |

## 9. Trade-offs and Limitations

- **PostgreSQL Haversine full scan vs. spatial index:** Current rider selection evaluates Haversine distance over eligible `riders` rows in PostgreSQL. Simple, accurate, and zero extra infrastructure at assignment scale (`<= 100` riders), but a larger fleet would benefit from PostGIS GiST indexing or Redis GEO pre-filtering.
- **In-memory SSE registry (single-instance assumption):** `OrderTrackingBroadcaster` holds `SseEmitter` instances in a JVM `ConcurrentHashMap`. Running multiple app replicas requires adding a cross-instance broadcast bus (e.g., Redis Pub/Sub).
- **Non-persistent Valkey Free tier:** Render Free Key Value (`25 MB` RAM, `50` connections, Valkey 8) has no disk persistence. PostgreSQL remains authoritative; after a Valkey restart, `MKSTREAM` recreates the stream/group and the recovery sweep requeues undispatched `READY` + `SUCCEEDED` orders.
- **Free-tier cold starts and sleep:** Render Free Web Services sleep after `15` minutes idle (`~1 min` cold start). External 24/7 uptime pingers are intentionally avoided so active workers do not prevent Neon PostgreSQL's `5`-minute autosuspend.
- **ETA assumptions:** Straight-line Haversine distance at `25 km/h` rounded upward to whole minutes; ignores traffic, road networks, and restaurant prep time.
- **G2 moving-rider simulator status:** Not implemented in the application. Location movement is currently driven externally via `POST /api/riders/{id}/location` (e.g., by integration tests or an evaluator harness).
- **Standalone plaintext Redis configuration:** `RedisConfiguration` does not currently support `rediss://` TLS or Redis ACL usernames.
- **Pending external checks:** Live Gemini API verification, live Render Free + Neon Free + Valkey Free deployment, and re-running `DispatchLoadIT` on the latest commit remain outstanding.
