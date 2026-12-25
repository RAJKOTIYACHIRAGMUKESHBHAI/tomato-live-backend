# Tomato Live Backend

Real-time food delivery, concurrent rider dispatch, live SSE order tracking, and grounded AI support backend built with Java 21, Spring Boot 3.4, PostgreSQL, Redis, and Flyway.

The built-in **Live Control Center** is available at `http://localhost:8080/` after starting the application. It exercises actor seeding, orders and signed payment webhooks, restaurant transitions, rider dispatch/location, SSE tracking, and grounded support. Configuration examples are in [`.env.example`](.env.example); Spring Boot does not load that file automatically, so export its values in your shell or deployment environment.

## Core Architecture

- Role-Based JWT Auth & Unified Errors: Stateless Spring Security (CUSTOMER, RESTAURANT, RIDER, ADMIN) with consistent JSON error envelopes (code, message, status, timestamp, details).
- Idempotent Orders & Explicit State Machine: Idempotency-Key backed order creation (PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED / CANCELLED) with order_events audit history.
- HMAC-SHA256 Signed Payment Webhooks: Constant-time MessageDigest.isEqual verification, 5-minute replay window protection, and deduplication via webhook_events.
- Redis GEO Rider Tracking & Scheduled Dispatch:
  - Rider GPS pings update Redis GEOADD riders:online and a 60s TTL heartbeat key (rider:{id}:seen), auto-marking silent riders offline.
  - READY orders push onto Redis dispatch:queue; a scheduled worker matches the nearest eligible online rider with available capacity and issues a 30s expiring offer.
  - Atomic offer acceptance claims the READY orders row first, then updates the offer and rider capacity before inserting an assignment protected by UNIQUE(order_id), preventing double-assignment under concurrent load.
- Real-Time SSE Tracking & Haversine ETA: GET /api/orders/{id}/track emits an immediate snapshot and streams live status/rider coordinate updates with dynamic ETA calculation.
- Grounded AI Support: POST /api/support/ask queries deterministic DB/Redis tools (get_order_status, get_order_timeline, get_rider_location, check_payment_status), classifies likely delay causes from those facts, and uses a deterministic answer fallback if optional Gemini generation is unavailable.

## Configuration

The application reads these environment variables (defaults are for local development):

| Variable | Default | Purpose |
| --- | --- | --- |
| `PORT` | `8080` | HTTP listen port. |
| `TOMATO_DB_URL` | `jdbc:postgresql://127.0.0.1:5439/tomatolive` | PostgreSQL JDBC URL. |
| `TOMATO_DB_USER` | `tomato` | PostgreSQL username. |
| `TOMATO_DB_PASSWORD` | `secret` | PostgreSQL password. |
| `REDIS_HOST` | `127.0.0.1` | Redis host. |
| `REDIS_PORT` | `6379` | Redis port. |
| `REDIS_PASSWORD` | empty | Redis password. |
| `ENABLE_EVAL_HOOKS` | `true` | Enables the public evaluation actor-seeding endpoint. Disable outside evaluation/development. |
| `PAYMENT_WEBHOOK_SECRET` | development fallback in `application.yml` | HMAC webhook secret. |
| `JWT_SECRET` | development fallback in `application.yml` | JWT signing/verification key. Override in deployed environments. |
| `APP_GEMINIAPIKEY` | empty/not configured | Optional Gemini support-answer key (`app.gemini-api-key`). |

Do not use the development fallback secrets in production.

## Local Quickstart

1. Start PostgreSQL and Redis: docker compose up -d
2. Run application: ./mvnw spring-boot:run
3. Run concurrency integration tests: ./mvnw test
4. Build the container image: docker build -t tomato-live-backend .

On Windows, run the Maven wrapper commands as `.\mvnw.cmd spring-boot:run` and `.\mvnw.cmd test`.

The optional G2 load run is `python scripts/simulate_load.py`. It creates 100 riders, 5 restaurants, 50 customers, and 200 orders in the configured local database; its `BASE_URL` guard accepts only `localhost`, `127.0.0.1`, or `[::1]`.

## Key API Endpoints

- GET /health: Public health check
- GET /api/health: Public health check alias
- GET /docs: Swagger / OpenAPI UI
- GET /v3/api-docs/**: OpenAPI document endpoints
- POST /api/eval/actors: Seed test riders, restaurants, customers and JWTs (public when enabled)
- POST /api/orders: Create order (CUSTOMER, or ADMIN with `customer_id`; requires `Idempotency-Key`)
- GET /api/orders/{id}: Get order
- POST /api/orders/{id}/status: Transition order state
- POST /api/payments/webhook: Signed payment webhook (`X-Signature: t=...,v1=...`)
- POST /api/riders/{id}/location: Push live GPS coordinates (RIDER)
- GET /api/riders/{id}/offers: Fetch active dispatch offers (RIDER)
- POST /api/riders/{id}/offers/{offerId}/accept: Atomically accept dispatch offer (RIDER)
- GET /api/orders/{id}/track: Live SSE tracking stream
- POST /api/support/ask: Grounded AI support with delay diagnostics

## Test Logins & Actor Seeding

There are no fixed login credentials or login endpoint. In evaluation mode, seed test actors and receive role JWTs from the public `POST /api/eval/actors` endpoint:

```sh
curl -sS -X POST http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders":3,"restaurants":1,"customers":1,"near":{"lat":21.1702,"lng":72.8311},"rider_capacity":2}'
```

The response contains actor IDs and JWTs for the seeded riders, restaurant, and customer. The evaluation endpoint is enabled by default for local development; set `ENABLE_EVAL_HOOKS=false` outside evaluation environments. The Live Control Center can seed actors and retain their tokens in browser local storage for this local demo.

## Feature Status

| ID | Status | Implemented capability |
| --- | --- | --- |
| M1 | Complete | Stateless JWT authentication with CUSTOMER, RESTAURANT, RIDER, and ADMIN roles. |
| M2 | Complete | Idempotent order creation, validated status transitions, and order event history. |
| M3 | Complete | HMAC-signed payment webhook, replay-window check, and provider-event deduplication. |
| M4 | Complete | Redis GEO-based nearby rider selection, timed offers, and transactional offer acceptance. |
| M5 | Complete | Authorized SSE order tracking with snapshot, live updates, and Haversine ETA. |
| M6 | Complete | A PLACED order cannot transition to ACCEPTED until `paid_at` is set by successful payment processing. |
| M7 | Complete | Grounded support diagnostics from database/Redis tools with optional Gemini phrasing and deterministic fallback. |
| G1 | Complete | Deterministic support tools and delay classification are exposed through `POST /api/support/ask`. |
| G2 | Complete | `scripts/simulate_load.py` exercises seeded actors, payments, orders, and concurrent offer acceptance against a local instance. |
| Bonus | Complete | Rider capacity permits multiple active assignments up to the configured per-rider capacity; this is capacity-based assignment, not route batching. |

## AI Usage Log

AI assistance was used to scaffold the single-file control center and load-simulation workflow and to draft/update repository documentation. The implementation was checked against the existing controllers, DTOs, services, and SQL rather than introducing new endpoints. Concurrency lock ordering was reviewed against `DispatchRepository.acceptOfferAtomically`; webhook signing was checked against the server's `t + "." + rawBody` HMAC-SHA256 verification; SQL behavior was reviewed against `V1__init.sql` and the `JdbcTemplate` statements. The Maven test suite exercises concurrent rider acceptance and its one-winner invariant.
