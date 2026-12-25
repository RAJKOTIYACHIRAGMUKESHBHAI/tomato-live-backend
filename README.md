# Tomato Live Backend

Real-time food delivery, concurrent rider dispatch, live SSE order tracking, and grounded AI support backend built with Java 21, Spring Boot 3.4, PostgreSQL, Redis, and Flyway.

## Core Architecture

- Role-Based JWT Auth & Unified Errors: Stateless Spring Security (CUSTOMER, RESTAURANT, RIDER, ADMIN) with consistent JSON error envelopes (code, message, status, timestamp, details).
- Idempotent Orders & Explicit State Machine: Idempotency-Key backed order creation (PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED / CANCELLED) with order_events audit history.
- HMAC-SHA256 Signed Payment Webhooks: Constant-time MessageDigest.isEqual verification, 5-minute replay window protection, and deduplication via webhook_events.
- Redis GEO Rider Tracking & Async Dispatch:
  - Rider GPS pings update Redis GEOADD riders:geo and a 60s TTL heartbeat key (rider:{id}:seen), auto-marking silent riders offline.
  - READY orders push onto Redis dispatch:queue; an async worker matches the nearest eligible online rider with available capacity and issues a 30s expiring offer.
  - Atomic offer acceptance via PostgreSQL UPDATE ... RETURNING + UNIQUE(order_id) assignment constraint prevents double-assignment under concurrent load.
- Real-Time SSE Tracking & Haversine ETA: GET /api/orders/{id}/track emits an immediate snapshot and streams live status/rider coordinate updates with dynamic ETA calculation.
- Grounded AI Support: POST /api/support/ask queries deterministic DB/Redis tools (get_order_status, get_order_timeline, get_rider_location, check_payment_status) and classifies delay causes without hallucinating state.

## Local Quickstart

1. Start PostgreSQL and Redis: docker compose up -d
2. Run application: ./mvnw spring-boot:run
3. Run concurrency integration tests: ./mvnw test

## Key API Endpoints

- GET /health ? Public health check
- GET /docs ? Swagger / OpenAPI UI
- POST /api/eval/actors ? Seed test riders, restaurants, customers and JWTs
- POST /api/orders ? Create order (CUSTOMER, Idempotency-Key required)
- POST /api/orders/{id}/status ? Transition order state
- POST /api/payments/webhook ? Signed payment webhook (X-Signature: t=...,v1=...)
- POST /api/riders/{id}/location ? Push live GPS coordinates (RIDER)
- GET /api/riders/{id}/offers ? Fetch active dispatch offers (RIDER)
- POST /api/riders/{id}/offers/{offerId}/accept ? Atomically accept dispatch offer (RIDER)
- GET /api/orders/{id}/track ? Live SSE tracking stream
- POST /api/support/ask ? Grounded AI support with delay diagnostics