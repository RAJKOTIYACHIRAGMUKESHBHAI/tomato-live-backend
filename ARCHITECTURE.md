# Tomato Live Architecture

## 1. System Overview & Tech Stack

Tomato Live is a food-delivery backend covering order creation and state changes, rider dispatch, payment webhook intake, live delivery tracking, and order-support diagnostics. The service is a single Spring Boot application; PostgreSQL is the durable system of record, while Redis provides short-lived location/heartbeat data, the dispatch work list, and transient live-event fan-out.

| Technology | Role and implementation rationale |
| --- | --- |
| Java 21 | The project's declared language/runtime baseline, pinned in Maven and used by both Docker build and runtime images. |
| Spring Boot 3.4.5 | Provides the HTTP API, dependency injection, validation, security, scheduling, and application packaging used by the modules. |
| PostgreSQL | Durable customer, restaurant, rider, order, event, payment, webhook, offer, and assignment records. Flyway manages schema changes, while explicit `JdbcTemplate` SQL supports conditional updates and transactions. The POM also includes the JPA starter, but there is no JPA entity/repository persistence path in this code. |
| Redis | Keeps rapidly changing GEO/heartbeat data, the dispatch work list, and low-latency per-order Pub/Sub notifications separate from durable relational state. |
| Docker | Provides a repeatable multi-stage image build: Eclipse Temurin 21 JDK Alpine builder and 21 JRE Alpine runtime. `docker-compose.yml` provides local PostgreSQL 16 and Redis 7 services. |
| Spring Security + JJWT | Stateless bearer JWT validation with `CUSTOMER`, `RESTAURANT`, `RIDER`, and `ADMIN` roles. |
| springdoc-openapi | Swagger UI at `/docs` and OpenAPI endpoints under `/v3/api-docs`. |
| Gemini API (optional) | Optional answer phrasing from verified support-tool context; a local deterministic response is used when no key is configured or a usable model response is unavailable. |

### Request and event flow

1. A customer submits `POST /api/orders` with an `Idempotency-Key`. The service inserts a `PLACED` order and its first `order_events` row in PostgreSQL. Repeated keys resolve to the original order.
2. Restaurant/admin status updates advance the order through the state machine. A successful transition to `READY` pushes the order ID onto Redis `dispatch:queue`.
3. The scheduled dispatch worker drains the queue. It finds nearby riders in the Redis GEO index within 25 km, then filters candidates against PostgreSQL online/capacity state and riders already offered that order. It creates a 30-second offer in PostgreSQL.
4. A rider accepts an offer through the rider API. A PostgreSQL transaction claims the READY order, accepts the offer, reserves rider capacity, records the assignment, and expires competing offers. Delivery status changes later release the rider's active-order count when the order reaches `DELIVERED`.
5. Rider pings update Redis GEO/heartbeat state and publish location events for that rider's active orders. Status transitions and successful payment webhooks also publish to each order's Redis Pub/Sub channel.
6. Authorized clients open `GET /api/orders/id/track`. The service sends an initial database snapshot, listens to the order's Redis channel, and streams updates with a calculated ETA over Server-Sent Events (SSE).
7. `POST /api/support/ask` checks the caller's association with the order and gathers order status, timeline, rider location, and payment facts from PostgreSQL/Redis. It classifies likely delay reasons from those facts and optionally asks Gemini to phrase an answer constrained by that context.

## 2. Package & Module Breakdown

All application packages are under `com.tomatolive`. Endpoints are listed as implemented; controller routes require a valid JWT unless the security rules below explicitly permit them anonymously. Role/ownership checks are enforced in the relevant services.

| Package | Core classes | Responsibility | Exposed endpoints |
| --- | --- | --- | --- |
| `com.tomatolive` | `TomatoLiveApplication` | Starts Spring Boot and enables scheduled jobs. | ??? |
| `com.tomatolive.auth` | `AuthPrincipal`, `JwtAuthFilter`, `JwtService`, `Role` | Parses and validates bearer JWTs, creates the authenticated actor/role, and supports a `token` query parameter for browser EventSource clients. | No auth-issuance controller. Eval actor seeding can return test JWTs. |
| `com.tomatolive.common` | `ApiError`, `ApiException`, `GlobalExceptionHandler`, `HealthController` | Shared API error envelope/exception mapping and health response. | `GET /health`, `GET /api/health` (public). |
| `com.tomatolive.config` | `OpenApiConfig`, `RedisConfig`, `SecurityConfig` | OpenAPI bearer-auth metadata, Redis message-listener container, stateless HTTP security and endpoint permits. | Swagger UI: `/docs`; OpenAPI: `/v3/api-docs/**`. |
| `com.tomatolive.dispatch` | `DispatchRepository`, `DispatchService`, `DispatchWorker` | PostgreSQL offer/assignment operations and atomic acceptance; nearby rider selection; scheduled dispatch, expiry, and retry processing. | No direct controller. Rider offer endpoints are in `riders`. |
| `com.tomatolive.eval` | `EvalController`, `EvalDtos`, `EvalService` | Optional development/evaluation fixture creation for riders, restaurants, customers, and role JWTs. | `POST /api/eval/actors` (public when enabled; enabled by default via configuration). |
| `com.tomatolive.orders` | `OrderController`, `OrderDtos`, `OrderRepository`, `OrderService`, `OrderStatus` | Idempotent order creation, order retrieval, role-aware status transitions, event history, and READY-order queueing. | `POST /api/orders`; `GET /api/orders/id`; `POST /api/orders/id/status`. |
| `com.tomatolive.payments` | `PaymentWebhookController`, `PaymentWebhookService`, `WebhookDtos` | Validates signed provider webhooks, deduplicates provider event IDs, records successful payments, and publishes payment events. | `POST /api/payments/webhook` (public at HTTP security layer; requires valid signature). |
| `com.tomatolive.riders` | `RiderController`, `RiderDtos`, `RiderLocationService`, `RiderRepository` | Rider location/heartbeat updates, silent-rider offline handling, and rider offer listing/acceptance. | `POST /api/riders/id/location`; `GET /api/riders/id/offers`; `POST /api/riders/id/offers/{offerId}/accept`. |
| `com.tomatolive.support` | `AiSupportService`, `SupportController`, `SupportDtos`, `SupportTools` | Ownership-checked support requests, deterministic database/Redis diagnostics and delay classification, optional Gemini answer generation, deterministic fallback. | `POST /api/support/ask`. |
| `com.tomatolive.tracking` | `EtaCalculator`, `TrackingController`, `TrackingService` | Haversine-based ETA, order snapshot/access checks, Redis Pub/Sub subscriptions, SSE updates, and emitter cleanup/heartbeats. | `GET /api/orders/id/track` (`text/event-stream`). |

The order status state machine is `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`, with cancellation permitted from `PLACED` or `ACCEPTED`. The service checks transitions and actor roles; the migration stores status values as strings and does not add a database status constraint.

### Authentication and API access

`SecurityConfig` is stateless and disables CSRF. Anonymous HTTP access is permitted for `GET /`, `GET /index.html`, `GET /favicon.ico`, `/health`, `/api/health`, documentation paths, `/api/eval/**`, `/api/payments/webhook`, and `/error`. Eval seeding is additionally conditional on `app.eval-hooks-enabled`. All other request dispatches require authentication; ownership and role restrictions are applied in services. Transitioning an order from `PLACED` to `ACCEPTED` requires `orders.paid_at IS NOT NULL`; otherwise the service returns `409 Conflict` with code `PAYMENT_REQUIRED`.

JWTs contain the actor UUID as subject and a role claim, are signed using `JWT_SECRET`-backed configuration, and expire after 24 hours. There is no login/token endpoint in the application. For SSE, the filter accepts a `token` query parameter because native browser EventSource cannot set an Authorization header. `DispatcherType.ASYNC` and `DispatcherType.ERROR` are permitted to allow the async SSE lifecycle after the initial authenticated/authorized request.

## 3. Database Schema & Data Integrity (PostgreSQL + Flyway)

Flyway applies `src/main/resources/db/migration/V1__init.sql`. Hibernate schema generation is disabled (`ddl-auto: none`). PostgreSQL is authoritative for orders, payment state, offers, and assignments; rider coordinate values are also present in the schema, although current location pings primarily update Redis.

### Tables

| Table | Columns and purpose |
| --- | --- |
| `customers` | `id UUID`, `name VARCHAR(100)`, `created_at TIMESTAMPTZ`; customer identity. |
| `restaurants` | `id UUID`, `name VARCHAR(100)`, `lat DOUBLE PRECISION`, `lng DOUBLE PRECISION`, `created_at TIMESTAMPTZ`; restaurant identity and dispatch origin. |
| `riders` | `id UUID`, `name VARCHAR(100)`, `capacity INT`, `active_order_count INT`, `is_online BOOLEAN`, nullable `lat DOUBLE PRECISION`/`lng DOUBLE PRECISION`, `last_seen_at TIMESTAMPTZ`, `created_at TIMESTAMPTZ`; capacity defaults to 2, count to 0, online to true, timestamps to `NOW()`. |
| `orders` | `id UUID`, `customer_id UUID`, `restaurant_id UUID`, nullable `rider_id UUID`, `status VARCHAR(30)`, `total NUMERIC(10,2)`, nullable `delivery_lat DOUBLE PRECISION`/`delivery_lng DOUBLE PRECISION`, nullable `paid_at TIMESTAMPTZ`, `idempotency_key VARCHAR(255)`, `created_at`/`updated_at TIMESTAMPTZ`. |
| `order_events` | `id BIGSERIAL`, `order_id UUID`, nullable `from_status VARCHAR(30)`, `to_status VARCHAR(30)`, nullable `actor_id UUID`, `created_at TIMESTAMPTZ`; state-transition history. |
| `offers` | `id UUID`, `order_id UUID`, `rider_id UUID`, `status VARCHAR(20)`, `expires_at TIMESTAMPTZ`, `created_at TIMESTAMPTZ`; dispatch offers. |
| `assignments` | `id UUID`, `order_id UUID`, `rider_id UUID`, `accepted_at TIMESTAMPTZ`; canonical accepted assignment, at most one per order. |
| `payments` | `id UUID`, `order_id UUID`, `amount NUMERIC(10,2)`, `status VARCHAR(20)`, `created_at TIMESTAMPTZ`; payment records. |
| `webhook_events` | `provider_event_id VARCHAR(255)`, `processed_at TIMESTAMPTZ`; provider-event deduplication ledger. |

### Exact integrity constraints

- Every table has a primary key: each UUID `id` column except `order_events.id` (`BIGSERIAL`); `webhook_events.provider_event_id` is its primary key.
- `orders.customer_id` references `customers.id`; `orders.restaurant_id` references `restaurants.id`; nullable `orders.rider_id` references `riders.id`.
- `order_events.order_id` references `orders.id`.
- `offers.order_id` references `orders.id`; `offers.rider_id` references `riders.id`.
- `assignments.order_id` references `orders.id`; `assignments.rider_id` references `riders.id`.
- `payments.order_id` references `orders.id`.
- `orders.idempotency_key` is `NOT NULL UNIQUE`; `assignments.order_id` is `NOT NULL UNIQUE`. These are the only non-primary-key UNIQUE constraints in this migration.
- The migration declares `NOT NULL` on required IDs, names, restaurant coordinates, rider capacity/count/online flag/last-seen, order customer/restaurant/status/total/idempotency key/timestamps, event order/to-status/timestamp, offer order/rider/status/expiry/creation timestamp, assignment order/rider/accepted timestamp, payment order/amount/status/creation timestamp, and webhook event timestamp. Nullable fields are the optional rider/location/payment/status-transition values shown above.
- There are **no `CHECK` constraints** in `V1__init.sql`: status vocabularies, positive order totals, coordinate bounds, rider capacity/count relationships, and offer status values are not enforced by database CHECK clauses.
- Indexes: `idx_offers_rider_status (offers.rider_id, offers.status)`, `idx_offers_status_expires (offers.status, offers.expires_at)`, and `idx_order_events_order (order_events.order_id, order_events.created_at)`.

## 4. Redis Data Structures & Key Design

| Key/channel | Redis type | Read/write behavior and expiration |
| --- | --- | --- |
| `riders:online` | GEO sorted-set index | `EvalService.RIDERS_GEO_KEY` is `riders:online`. Rider pings and eval seeding `GEOADD` member IDs at `(longitude, latitude)`; dispatch performs ascending-distance radius lookup within 25 km. Tracking/support read positions, and the silent-rider sweeper removes an offline rider from this GEO index. There is no key-level TTL. |
| `rider:id:seen` | String | Heartbeat value is the current epoch-second string with a 60-second TTL, refreshed by rider location pings and eval seeding. A scheduled sweep every 10 seconds checks database-online riders; if the key is absent, it marks the rider offline in PostgreSQL and removes that member from `riders:online`. |
| `dispatch:queue` | List | READY order IDs are `LPUSH`ed; worker uses `RPOP`, giving FIFO behavior. A scheduled worker drains it every 200 ms. Every second, expiry/recovery processing requeues expired-offer orders and READY/unassigned orders with no live offer. Redis list entries have no TTL; the recovery query provides a database-backed repair path if an entry was lost. |
| `order:events:orderId` | Pub/Sub channel (not a stored key) | Status, rider-location, and payment notifications are published for the order. The tracking service subscribes while local SSE emitters exist and removes its subscription when the last emitter closes. Pub/Sub messages are transient and are not replayed to later subscribers. |

Redis Pub/Sub messages are transient and are not retained or replayed.

## 5. Concurrency, Idempotency & Security Guarantees

### Order idempotency

`POST /api/orders` requires a non-blank `Idempotency-Key`. The value is trimmed and inserted into `orders.idempotency_key`, which has a global unique constraint. `OrderRepository.insertOrderIfAbsent` uses `ON CONFLICT (idempotency_key) DO NOTHING`; a successful insert creates the initial event, while a conflict looks up and returns the already stored order (HTTP 200 rather than 201). The key, not a hash of the request body, defines idempotency: a retry with a different body but the same key still resolves to the original order.

### Paid-before-accept rule

The `PLACED -> ACCEPTED` transition is allowed only when `orders.paid_at IS NOT NULL`. If `paid_at` is null, `OrderService` rejects the transition with `409 Conflict`, code `PAYMENT_REQUIRED`, and message `Order cannot be accepted before payment succeeds`.

### Atomic rider dispatch acceptance

`DispatchRepository.acceptOfferAtomically` executes within a PostgreSQL transaction. It first reads offer metadata without locking, validates the rider/expiry/pending state, then takes locks in this order:

1. **Claim parent `orders` row first:** conditional `UPDATE orders ... WHERE status = 'READY' AND rider_id IS NULL` assigns the rider. This obtains the order-row lock and serializes competing offers for the same order.
2. **Update the offer:** conditional update changes the winning pending, unexpired offer to `ACCEPTED`; the offer is rechecked after the order claim.
3. **Reserve rider capacity:** conditional `UPDATE riders SET active_order_count = active_order_count + 1 ... active_order_count < capacity` increments only when capacity remains.
4. **Insert assignment:** insert into `assignments`; unique `assignments.order_id` independently prevents a second canonical assignment. Other pending offers for this order are marked expired.

The parent-first order is consistent among contenders for a given order, preventing the competing acceptance transactions from taking the same order/offer/rider locks in opposite order. The conditional updates, transaction rollback, and unique assignment constraint yield one winner; a concurrent loser gets a `409 Conflict` (for example `ORDER_ALREADY_ASSIGNED`, `OFFER_UNAVAILABLE`, or `RIDER_AT_CAPACITY`) and its partial changes roll back. Capacity updates are also conditional, so concurrent assignments cannot increment past the configured capacity through this path.

### Payment webhook authenticity and replay handling

`POST /api/payments/webhook` verifies `X-Signature` before parsing/processing the event. The accepted header contains `t=<epoch-seconds>,v1=<hex>`; HMAC-SHA256 is computed over `t + "." + rawBody` with the configured webhook secret. The timestamp must be within an absolute 300-second window. The expected lowercase hex signature and supplied lowercase signature are compared with `MessageDigest.isEqual`.

Within the same database transaction, `webhook_events.provider_event_id` is inserted using `ON CONFLICT DO NOTHING`. A previously recorded ID returns `already_processed`; successful payment event types add a `payments` row, set `orders.paid_at` once, and publish a transient payment event. Payment success does not itself transition the order from `PLACED` to `ACCEPTED`. The code does not compare the webhook amount with the order total.

### Stateless auth and SSE

JWT authentication uses the actor UUID and one of `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`; generated JWTs expire after 24 hours. Order, tracking, rider, and support services apply their own role/ownership checks. The webhook and eval paths are HTTP-permitted, but webhook authenticity is enforced in the service; eval is only exposed when the conditional property is enabled (default `true`).

SSE's initial request still requires a valid JWT and order association. Browser EventSource can pass the JWT through `?token=...`; query-string credentials can appear in URL logs and should be handled accordingly by deployments. `DispatcherType.ASYNC` is permitted so Spring Security does not reject the servlet's async redispatch; this permit does not replace the initial request's authentication and tracking authorization.

## 6. Real-Time Tracking (SSE + Haversine ETA) & Grounded AI Support

### Tracking and ETA

`TrackingService.subscribe` loads an order/restaurant/rider snapshot from PostgreSQL and checks that the caller is its customer, restaurant, assigned rider, or an admin. It creates an unbounded-timeout `SseEmitter`, registers a Redis listener for `order:events:orderId`, and immediately sends a `snapshot` event containing order/status/rider/ETA data. Rider coordinates prefer the Redis GEO location, then fall back to the rider's PostgreSQL coordinates. SSE comments are sent as keepalives every 15 seconds; emitter callbacks and send failures remove emitters and eventually remove the Redis listener.

On Pub/Sub updates, the service uses the payload's `type` as the SSE event name (`status`, `rider_location`, or `payment_succeeded`), reloads current order state, and enriches the event with ETA and current status where available. Rider location events are emitted only for orders in `ACCEPTED`, `READY`, or `PICKED_UP` status for that rider. Redis Pub/Sub is live-only, so the initial database snapshot is the state recovery point for a newly connected client; it is not an event-log replay.

`EtaCalculator` uses the Haversine formula with Earth radius 6,371 km and a fixed average city speed of 22 km/h. It returns zero for delivered/cancelled orders. Before pickup it estimates the larger of the status-specific preparation buffer and rider-to-restaurant travel time, then adds restaurant-to-dropoff travel time; after pickup it estimates rider-to-dropoff time. When rider coordinates are unavailable it uses fixed/default estimates. This is a simple distance-and-average-speed estimate, not a traffic-aware routing service.

### Support diagnostics and optional language generation

`AiSupportService.ask` runs the following deterministic support tools after verifying the order exists and caller ownership:

| Tool | Facts returned |
| --- | --- |
| `getOrderStatus` | Current order/customer/restaurant/rider IDs, restaurant name, status, total, payment timestamp/state, and creation/update times. |
| `getOrderTimeline` | Ordered `order_events` entries with from/to statuses and timestamps. |
| `getRiderLocation` | Assigned rider identity/name/online state, latest Redis GEO location (database fallback), heartbeat-aware online result, ETA; if unassigned, count of online riders with available capacity and ETA. |
| `checkPaymentStatus` | Payment records for the order and whether any payment row exists. |
| `classifyDelayReason` | Deterministic reason derived from status, payment state, elapsed time since update, rider assignment, and available-rider count (for example `PAYMENT_PENDING`, `NO_RIDER_AVAILABLE`, or `OUT_FOR_DELIVERY`). |

The tools are backed by SQL/Redis reads rather than free-form model knowledge. If the optional `app.gemini-api-key` property is configured (as `APP_GEMINIAPIKEY` in Spring Boot's environment-variable form), the service submits only the collected context and question to Gemini 2.5 Flash with a low temperature and explicit instructions to use only verified facts; a missing key, failed request, or empty response uses the deterministic local answer template. The model path is therefore context-grounded by prompt and fallback, but generated wording itself is not a formal proof against model hallucination.

## 7. Failure Modes, Trade-offs & Production Scaling Roadmap

### Current behavior and limitations

- **Silent rider / expired heartbeat:** heartbeat keys expire after 60 seconds. The 10-second sweeper notices missing keys among riders marked online, marks them offline in PostgreSQL, and removes their GEO member so dispatch no longer selects them. If Redis is unavailable, the location, heartbeat, dispatch GEO lookup, and Pub/Sub functions are impaired; PostgreSQL retains the last persisted rider location, which is not refreshed on every ping for riders already marked online.
- **Offer timeout / no candidate:** offers expire after 30 seconds. A scheduled pass every second marks pending expired offers and requeues their orders; it also scans READY/unassigned orders with no unexpired pending offer. If no eligible nearby rider exists, an offer is not created and the periodic scan retries.
- **Gemini unavailable:** an absent API key, non-success response, malformed/empty generated response, or request exception falls back to a deterministic response built from tool facts. Support diagnostics still happen before the model call.
- **Pub/Sub and process-local SSE state:** Redis Pub/Sub has no durable replay. `TrackingService` stores emitter/listener maps in process memory; this supports one application instance but does not coordinate subscribers across replicas. A message published while a subscriber is disconnected is not recovered as an event.
- **Dispatch queue:** Redis list work is volatile. The periodic database scan can reconstruct READY/unassigned work without a valid active offer, but there is no durable queue acknowledgment protocol.
- **Evaluation endpoint:** `/api/eval/actors` is publicly permitted and enabled by default. It creates fixtures and returns JWTs; disable it with `ENABLE_EVAL_HOOKS=false` outside evaluation/development deployments.
- **Secrets and local defaults:** `application.yml` includes development fallback credentials/secrets. Override them with deployment-specific values; do not rely on defaults in production. The Docker image only packages/runs the app and expects PostgreSQL/Redis to be supplied separately.
- **Other implementation trade-offs:** status and idempotency rules are partly service-enforced rather than database CHECK constraints; webhook amount/order-total matching is not implemented; ETA uses straight-line distance and fixed average speed. Scheduled worker exception handling is intentionally lightweight, so production operations need external logging/monitoring and alerting.

### Scaling roadmap

1. Replace or augment the Redis list with Kafka/RabbitMQ (or another durable event bus) for acknowledged work, retry/dead-letter handling, and event history/replay.
2. Add a shared SSE fan-out layer (for example broker-backed subscriptions) and connection ownership/routing so multiple application replicas can serve the same order's clients. Consider connection limits and backpressure.
3. Add PostgreSQL read replicas for read-heavy tracking/support queries after measuring load, while keeping state transitions, idempotency, webhook deduplication, and assignment transactions on the primary.
4. Add production-grade observability, database/Redis health checks, bounded retries/timeouts, secret management, and explicit migration/backup procedures before increasing replica count.

### Configuration and local commands

Environment variables/property bindings used by the application:

| Variable | Default | Purpose |
| --- | --- | --- |
| `PORT` | `8080` | HTTP listen port. |
| `TOMATO_DB_URL` | `jdbc:postgresql://127.0.0.1:5439/tomatolive` | PostgreSQL JDBC URL. |
| `TOMATO_DB_USER` | `tomato` | PostgreSQL username. |
| `TOMATO_DB_PASSWORD` | `secret` | PostgreSQL password. |
| `REDIS_HOST` | `127.0.0.1` | Redis host. |
| `REDIS_PORT` | `6379` | Redis port. |
| `REDIS_PASSWORD` | empty | Redis password. |
| `ENABLE_EVAL_HOOKS` | `true` | Controls the eval controller conditional. |
| `PAYMENT_WEBHOOK_SECRET` | development fallback in `application.yml` | HMAC webhook secret. |
| `JWT_SECRET` | development fallback in `application.yml` | HMAC key used to sign/verify JWTs; must meet JJWT's key-size requirements. |
| `APP_GEMINIAPIKEY` | empty/not configured | Optional Gemini key mapped to `app.gemini-api-key`. |

Local dependencies and application commands (also listed in `README.md`):

```sh
docker compose up -d
./mvnw spring-boot:run
./mvnw test
```

The Maven wrapper commands can be run on Windows as `.\mvnw.cmd spring-boot:run` and `.\mvnw.cmd test`. The Docker image is built from the root with `docker build -t tomato-live-backend .`; it uses the `PORT` variable for its runtime port and requires external database and Redis configuration.

## 8. System & Concurrency Diagram

```mermaid
flowchart LR
    Customer[Customer] -->|"Create order + Idempotency-Key"| API[Tomato Live API]
    API -->|"PLACED order and events"| DB[(PostgreSQL<br/>ACID transactions)]

    Payment[Payment HMAC Webhook] -->|"Signed payment.succeeded"| API
    API -->|"Payment record and paid_at"| DB

    Restaurant[Restaurant] -->|"ACCEPTED then READY"| API
    API -->|"LPUSH READY order"| Queue[(Redis<br/>dispatch:queue)]
    Queue --> Worker[DispatchWorker]
    Worker -->|"Find nearby eligible riders"| Geo[("Redis<br/>riders:online GEO<br/>rider:id:seen 60s TTL")]
    Worker -->|"Read offers, capacity, order state"| DB
    Worker -->|"Persist 30s offer"| DB

    Rider -->|"Location and heartbeat"| Geo
    Rider -->|"GET /api/riders/:id/offers; POST /api/riders/:id/offers/:offerId/accept"| API
    API -->|"Parent order row lock first;<br/>conditional offer and capacity updates"| DB
    DB -->|"UNIQUE assignments.order_id<br/>one assignment per order"| API

    DB -->|"Order snapshot and status"| Tracking[TrackingService]
    Geo -->|"Rider coordinates"| Tracking
    API -->|"Publish status/payment events"| Events[(Redis<br/>order:events:id Pub/Sub)]
    Geo -->|"Publish rider updates"| Events
    Events --> Tracking
    Tracking -->|"SSE snapshot and live updates"| Customer

    Customer -->|"Support question"| API
    API -->|"Grounded order, timeline,<br/>rider, payment tools"| Support[AiSupportService]
    Support --> DB
    Support --> Geo
    Support -->|"Grounded answer / deterministic fallback"| Customer
```
