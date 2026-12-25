# Tomato Live - order dispatch & live tracking backend

Backend for a food delivery marketplace: customers place orders, restaurants accept and
prepare them, an **asynchronous dispatch worker** offers each ready order to the nearest
free rider, and the customer tracks the rider live over **SSE** with a real ETA.

Java 17, Spring Boot 3.4, JPA (H2 by default, PostgreSQL in Docker), in-memory geo index.
One deployable, clear modules, no external services required.

```
 mvn spring-boot:run          # http://localhost:8080   docs: http://localhost:8080/docs
 docker compose up --build    # API + PostgreSQL
 python3 scripts/simulate.py  # 100 riders, 300 orders, live
 mvn test                     # 21 tests incl. the dispatch race test
```

A full code walkthrough - request to controller, service, repository, and every endpoint -
is in [`docs/Tomato-Live-Code-Walkthrough.pdf`](docs/Tomato-Live-Code-Walkthrough.pdf)
(source: [`docs/code-walkthrough.html`](docs/code-walkthrough.html)).

Architecture: [`ARCHITECTURE.md`](ARCHITECTURE.md) · Environment reference: [`.env.example`](.env.example)

Local setup needs Java 17+ and Maven (or Docker); the defaults run with no environment
variables. `.env.example` documents every variable for deployment - Spring does not read the
file itself, copy the values into your shell, Docker Compose, or the hosting dashboard.

Deployment: see [`docs/DEPLOY.md`](docs/DEPLOY.md) - Vercel container runtime (including the
serverless caveats) and an always-on container host for the 100-rider simulator.

---

## 1. API

OpenAPI / Swagger UI: **`/docs`**. Every error uses the same shape:

```json
{"error": {"code": "ILLEGAL_TRANSITION", "message": "...", "details": {"from": "PLACED", "to": "DELIVERED"}},
 "path": "/api/orders/ord_x/status", "timestamp": "2026-12-22T14:40:24Z"}
```

| Method | Path | Who | Purpose |
|---|---|---|---|
| POST | `/api/orders` | customer, admin | Create order. Send `Idempotency-Key` to get deduplication. |
| POST | `/api/orders/:id/status` | see roles below | Move order through the state machine |
| GET | `/api/orders/:id` | any authenticated | Order + rider + live ETA + timeline |
| GET | `/api/orders/:id/track` | any authenticated | **SSE** stream (`?token=` also accepted) |
| POST | `/api/riders/:id/location` | rider (self) | Location ping, expected every 5 s |
| GET | `/api/riders/:id/offers` | rider (self) | Pending offers with expiry countdown |
| POST | `/api/riders/:id/offers/:offerId/accept` | rider (self) | Accept inside the 30 s window |
| POST | `/api/riders/:id/offers/:offerId/reject` | rider (self) | Decline, order is re-dispatched |
| POST | `/api/payments/webhook` | provider (HMAC) | Signed `payment.succeeded` / `payment.failed` |
| POST | `/api/support/ask` | any authenticated | Grounded "where is my order?" / "why is it late?" |
| POST | `/api/support/classify-delay` | any authenticated | Delay reason classification for one order |
| GET | `/api/support/ops/delays` | admin | All late orders + classified reasons |
| GET | `/api/dispatch/insights` | admin | Surge, waiting orders, available riders, queue depth |
| POST | `/api/eval/actors` | eval only | Create riders / restaurants / customers + JWTs |
| POST | `/api/eval/token` | eval only | Mint a JWT by hand (manual testing) |

### Auth

JWT bearer tokens (HMAC-SHA; the algorithm follows key length, HS384 with the default secret), roles `customer`, `restaurant`, `rider`, `admin`.
`POST /api/eval/actors` returns a token for every actor it creates, `POST /api/eval/token`
mints one for manual use:

```bash
TOKEN=$(curl -s -X POST localhost:8080/api/eval/token \
  -H 'content-type: application/json' \
  -d '{"role":"admin","id":"adm_1","name":"Ops"}' | jq -r .token)
```

Browser `EventSource` cannot send headers, so the tracking endpoint also accepts
`?token=<jwt>` (or `?access_token=`).

Write operations are strictly role-scoped (only the owning restaurant can accept/prepare,
only the assigned rider can pick up/deliver, only participants can cancel). Read endpoints
(`GET /api/orders/:id`, the tracking stream) require a valid token but are not
participant-scoped, so an operations dashboard can watch any order; order ids are random.

### Order lifecycle

```
                 restaurant            restaurant             rider              rider
PLACED ──accept──▶ ACCEPTED ──ready──▶ READY ──pick up──▶ PICKED_UP ──deliver──▶ DELIVERED
   │                  │                 │
   └──── customer / restaurant / rider ─┴──────▶ CANCELLED   (never after PICKED_UP)
```

Illegal transitions return `409 ILLEGAL_TRANSITION` and are rejected under the order row
lock. `total` is computed from `items` (or taken from the body), and the response always
contains `id`, `status` and `total` as required.

### Idempotent order creation

`Idempotency-Key` is unique in the database and the request body is hashed:

* same key + same body -> `200` and the original order (no duplicate);
* same key + different body -> `409 IDEMPOTENCY_KEY_REUSED`;
* new key -> `201 Created` with `Location: /api/orders/{id}`.

A request without the header is accepted (so a quick manual `curl` works) but it cannot be
deduplicated; the automated contract always sends the header.

### Payments

`X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`, secret
`whsec_aiopen_r2_test` by default (`WEBHOOK_SECRET`).

* wrong signature -> `401 INVALID_SIGNATURE`
* timestamp older than 5 minutes -> `401 SIGNATURE_EXPIRED`
* same event id twice -> `409 DUPLICATE_EVENT` (event ids are a unique column, so a replay
  can never be applied twice)
* valid `payment.succeeded` -> order becomes `PAID`. With `PAYMENTS_MODE=webhook` the
  restaurant cannot move an order to `ACCEPTED` before that (`409 PAYMENT_REQUIRED`).

The default mode is `mock`: the mock checkout treats the order as paid at creation, which
keeps the dispatch simulation independent from the payment provider. Set
`PAYMENTS_MODE=webhook` (as `docker-compose.yml` does) to enforce payment gating.

### Tracking (SSE)

```
GET /api/orders/{id}/track?token=<jwt>
```

Immediately sends `snapshot` (order, rider, rider location, ETA), then:

| event | when | data |
|---|---|---|
| `status` | every transition | full order view |
| `rider_assigned` | offer accepted | order view |
| `rider_location` | each rider ping (max every 5 s) | lat/lng + ETA |
| `eta` | ping / assignment | `eta_minutes`, `eta_seconds`, distance |
| `payment` | webhook applied | `payment_status` |

Heartbeat comments every 15 s keep proxies from closing the stream; the stream is closed
when the order is delivered or cancelled.

```bash
curl -N "localhost:8080/api/orders/$ORDER/track?token=$CUSTOMER_TOKEN"
```

---

## 2. Architecture

```
                    ┌─────────────────────────────────────────────┐
 HTTP (REST)        │  api/ controllers: orders, riders, payments, │
 JWT auth ─────────▶│  support, dispatch, eval, auth               │
                    └───────────────┬─────────────────────────────┘
                                    │
                    ┌───────────────▼──────────────┐
                    │ service/ domain logic        │
                    │  OrderService (state machine)│
                    │  RiderService (pings/offers) │
                    │  PaymentService (HMAC)       │
                    │  SupportService (tools)      │
                    └───────┬──────────────┬───────┘
                            │              │
          queue (in-proc)   │              │  O(1) write
                    ┌───────▼───────┐   ┌──▼──────────────────────┐
                    │ DispatchService│   │ LocationStore (geo grid)│
                    │ 2-4 workers    │◀──│ nearest rider queries   │
                    │ surge priority │   └─────────────────────────┘
                    └───────┬───────┘
                            │ row-locked transactions
                    ┌───────▼───────┐        ┌─────────────────────┐
                    │ PostgreSQL/H2 │        │ TrackingService SSE │
                    │ orders/offers │───────▶│ per order fan-out   │
                    │ riders/events │        └─────────────────────┘
                    └───────────────┘
```

**Nothing dispatches inside an HTTP request.** `POST /status -> READY` commits, then puts
the order id on a `PriorityBlockingQueue`; worker threads pick it up. A reconciler runs
every 2 s for orders that lost their offer (timeout, restart) and expired offers are swept
every second.

### Module map

```
com.tomato.live
├── api/           REST controllers (thin, auth + DTO + view)
├── config/        props, security, OpenAPI, demo seed
├── domain/        JPA entities + the order state machine enum
├── repo/          Spring Data repositories (row locks, atomic capacity updates)
├── security/      JWT issue/parse, filter, Auth helpers
├── service/       OrderService, DispatchService, OfferService, RiderService,
│                  LocationStore (service/geo), EtaService, TrackingService,
│                  PaymentService, SupportService, EvalService, view assembly
└── web/           error format, exception handler, rate limit filter, DTOs
```

---

## 3. The three hard parts

### 3.1 Dispatch under concurrency - how double assignment is prevented

Four independent guards, all enforced by the database, not by JVM locks:

1. **Order row lock.** `OfferService.tryOffer` and `accept` load the order with
   `SELECT ... FOR UPDATE`. All transitions of one order are serialised.
2. **One live offer per order.** Before creating an offer the code checks for a `PENDING`
   offer inside the order lock, so two workers cannot offer the same order twice.
3. **Capacity is an atomic conditional UPDATE**:
   `UPDATE riders SET reserved_orders = reserved_orders + 1
    WHERE id = ? AND online = true AND active_orders + reserved_orders < capacity`
   A 0 row count means "no slot" and the candidate is skipped. Parallel workers can
   therefore never push a rider past capacity, even when 100 riders are matched at once.
4. **Assignment happens once.** `accept` re-checks under the order lock that
   `rider_id IS NULL`; the winner sets it, every other live offer for that order is
   `CANCELLED` and its reservation released. A second accept gets
   `409 ORDER_ALREADY_ASSIGNED`.

Verified by `DispatchConcurrencyTest`: 20 riders x capacity 2 compete for 40 orders with 8
accepting threads; every order gets exactly one rider, max 2 per rider, and a 41st order
stays unassigned. The simulator repeats this with 100/300 and reports zero violations.

### 3.2 Accepting after the timeout

Offers live 30 s (`OFFER_TTL_SECONDS`). The order id goes back to the queue and the rider
is added to the order's "already tried" set, so it moves to the next nearest rider.

A late accept is checked **before** the status check, inside the offer + order row locks:
if `expires_at < now`, the accept returns `409 OFFER_EXPIRED` and never assigns, whether or
not the expiry sweeper has already run. The slot is released once (guarded by the offer
status transition), so capacity accounting stays correct. `LateAcceptTest` covers exactly
this race.

### 3.3 Location writes at scale

* A ping is an **in-memory O(1) upsert** into a `ConcurrentHashMap` plus a **grid index**
  of 0.01° cells (~1.1 km); the rider is removed from the old cell only when it crosses a
  cell boundary. No database write on the hot path, no scan of all riders.
* Nearest-rider search visits only the rings of cells covering the 5 km radius and sorts
  by haversine distance - bounded work regardless of fleet size.
* The database is touched only when a rider comes online and at most every 10 s to refresh
  `last_seen`; a scheduler marks riders with no ping for 60 s offline (`ONLINE=false`), and
  dispatch ignores stale locations even before that sweep.

At 50k riders pinging every 5 s (10k writes/s) the write path is a map put; Redis GEO would
be the drop-in replacement if the fleet outgrew one process - the interface is one class.

### 3.4 ETA

`EtaService` uses real geometry and the rider's last ping: rider -> restaurant -> customer
at ~25 km/h plus a 2 minute pickup dwell; before assignment it falls back to
restaurant -> customer plus prep time. It is recomputed on every ping and pushed over SSE.
No ETA is ever negative and a delivered order reports 0.

---

## 4. Bonus features

| Bonus | Where | How it works |
|---|---|---|
| **Batching 2 orders on one route** | `DispatchService.dispatchOne` | When a candidate rider already carries an order whose pickup is within 2 km, their score is boosted by 1.5 km, so the second order is stacked on the same route. Capacity (default 2) still caps the load. Offers carry `"batched": true`. |
| **Surge-aware assignment** | `DispatchService.currentSurge`, priority queue | surge = 1 + 0.25 x (waiting READY orders / available riders), capped at 2.0. The queue is a priority queue ordered by surge, so premium orders are matched first; surge is stored on the offer/order and shown to riders and ops. |
| **Rate limiting** | `web/RateLimitFilter` | Token bucket per caller and endpoint class: order creation 500/s, location pings 12/s per rider, everything else 1000/s (all configurable). `429 RATE_LIMITED` + `Retry-After`. |
| G1 dispatch race tests | `DispatchConcurrencyTest`, `LateAcceptTest` | see above |
| G2 simulator | `scripts/simulate.py` | 100 moving riders ping every 5 s, 300 orders are placed, accepted, dispatched, picked up and delivered; prints double-assignment, capacity and delivery violations. |

---

## 5. Configuration

| Env | Default | Meaning |
|---|---|---|
| `PORT` | 8080 | HTTP port |
| `DB_URL` / `DB_USER` / `DB_PASSWORD` | H2 in-memory | any JDBC URL, PostgreSQL supported |
| `DDL_AUTO` | `update` | Hibernate schema mode |
| `JWT_SECRET` | dev secret | HMAC key, **>= 32 bytes** (HS256/384/512 chosen by length) |
| `JWT_TTL_SECONDS` | 86400 | token lifetime |
| `WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | HMAC secret for payment webhooks |
| `WEBHOOK_TOLERANCE_SECONDS` | 300 | replay window |
| `EVAL_HOOKS_ENABLED` | `true` | `/api/eval/**`; set `false` outside evaluation |
| `PAYMENTS_MODE` | `mock` | `mock` = paid at checkout, `webhook` = payment gates acceptance |
| `DISPATCH_RADIUS_METERS` | 5000 | nearest-rider radius |
| `OFFER_TTL_SECONDS` | 30 | accept window |
| `DISPATCH_WORKERS` | 2 | worker threads |
| `RIDER_OFFLINE_SECONDS` | 60 | ping silence before offline |
| `RATE_LIMIT_ENABLED` | true | enable/disable the rate limiter |

> The eval hooks mint identities, so they are behind `EVAL_HOOKS_ENABLED`. It is `true` by
> default here so the automated evaluation works out of the box; the Docker image sets it
> explicitly and `/api/eval/**` returns 404 when disabled.

---

## 6. Tests

```bash
mvn test
```

* `OrderApiTest` - contract fields, idempotency (same/different body), illegal transitions,
  role enforcement, consistent errors, grounded support answers.
* `DispatchConcurrencyTest` - 40 orders / 20 riders x 2 capacity under parallel accepts:
  zero double assignment, zero capacity violations, 41st order unassigned.
* `LateAcceptTest` - an accept after the offer TTL gets `409 OFFER_EXPIRED` and the order
  stays unassigned.
* `PaymentWebhookTest` - valid signature pays once; forged, tampered, expired and replayed
  events are rejected; unpaid orders cannot be accepted in webhook mode.
* `LocationStoreTest` - grid upserts, nearest ordering, radius/limit, stale filtering, cell
  boundary moves.
* `BatchingTest` - the second order of the same route is offered to the carrying rider with
  `batched=true`, the load reaches 2/2, and a third order cannot exceed capacity.
* `RiderOfflineTest` - a rider with no ping is marked offline after the silence window.
* `RateLimitTest` - a caller that exhausts its burst receives `429 RATE_LIMITED`.

---

## 7. Walkthrough answers

**How do you prevent double assignment?**
The order row is the single point of serialisation: every offer and every accept loads it
`FOR UPDATE`, so for a given order only one transaction can be inside at a time. Inside
that lock we (a) allow at most one `PENDING` offer, (b) only set `rider_id` if it is still
null, and (c) take a rider capacity slot with a conditional `UPDATE ... WHERE active +
reserved < capacity` before the offer exists. The loser of a race gets a 409 and its
reservation is released. The dispatch concurrency test and the simulator both assert zero
double assignments.

**What happens when a rider accepts after the timeout?**
The offer is already `EXPIRED` (sweeper) or is expired on read. `accept` checks the expiry
before anything else and returns `409 OFFER_EXPIRED`; it does not assign the order, and it
releases the reservation only if the offer was still `PENDING`. The order was re-queued
when the offer expired and was offered to the next nearest rider, who is not in the order's
tried set.

**How do location writes scale?**
Pings never touch the database on the hot path: they are an O(1) in-memory map update with
a grid-cell index, so write cost is constant and independent of fleet size. Nearest-rider
queries scan only the cells covering the radius (bounded work) instead of every rider.
Database writes are amortised (online flip + `last_seen` every 10 s) and offline detection
is a 5 s sweep. Redis GEO is a drop-in replacement for the store if one process is no
longer enough.

---

## 8. Trade-offs / next steps

* The dispatch queue is in-process. That is the simplest correct design for one deployable;
  for multi-instance deployments it becomes a Redis Stream / Kafka topic plus a per-order
  lock (or a `SELECT ... SKIP LOCKED` outbox) so workers can scale horizontally.
* Offers are push-only (riders poll `GET /offers` every second in the simulator). A
  production rider app would hold a WebSocket and receive the offer instantly.
* Location data is intentionally ephemeral (like Redis GEO with TTL). On restart riders
  re-seed with the next ping; orders and state live in the database.
* The support agent uses deterministic, explainable tool calls instead of an LLM so answers
  can never invent a status. `SupportService` is the single seam where an LLM planner with
  the same tools can be plugged in.

---

## 9. Test credentials (tokens)

There is no password login. Identities and JWTs are minted by the eval hooks, which are
enabled with `EVAL_HOOKS_ENABLED=true` (keep it on for evaluation, disable it afterwards).

Bulk actors (riders, restaurants, customers):

```bash
curl -X POST https://<host>/api/eval/actors \
  -H 'content-type: application/json' \
  -d '{"riders":3,"restaurants":1,"customers":1,
       "near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}'
```

The response contains an `id`, a `token` and (for riders) `capacity` for every actor:

```json
{"riders":[{"id":"rdr_...","token":"eyJ...","capacity":2}],
 "restaurants":[{"id":"rst_...","token":"eyJ..."}],
 "customers":[{"id":"cus_...","token":"eyJ..."}]}
```

Use any returned token as `Authorization: Bearer <token>`.

Single token for manual testing, including admin:

```bash
curl -X POST https://<host>/api/eval/token \
  -H 'content-type: application/json' \
  -d '{"role":"admin","id":"adm_demo","name":"Ops"}'
```

Roles: `customer`, `restaurant`, `rider`, `admin`. The demo seed (on an empty database)
creates `rst_demo`, `cus_demo` and `rdr_demo`, but not their tokens - mint one with
`/api/eval/token` if needed.

## 10. Feature status

| Requirement | Status | Where |
|---|---|---|
| M1 auth, roles, validation, one error format | Done | `security/*`, `web/GlobalExceptionHandler`, `web/Dtos` |
| M2 state machine, cancellation, idempotent create | Done | `domain/OrderStatus`, `OrderService` |
| M3 efficient locations, 60 s offline | Done | `service/geo/LocationStore`, `DispatchService` sweep |
| M4 nearest rider, 30 s offer, no double assignment, capacity | Done | `DispatchService`, `OfferService`, `RiderRepository` |
| M5 live SSE tracking with ETA | Done | `TrackingService`, `EtaService` |
| M6 signed webhook, replay-proof, payment gating | Done | `PaymentService`, `OrderService` |
| M7 grounded support, delay classification | Done | `SupportService`, `SupportController` |
| G1 dispatch race tests | Done | `DispatchConcurrencyTest`, `LateAcceptTest` |
| G2 simulator: 100 riders, 200+ orders | Done | `scripts/simulate.py` |
| Bonus: batching, surge, rate limiting | Done | `DispatchService`, `RateLimitFilter` |

Deployment note: on Vercel the 100 riders / 300 orders run takes ~13 minutes (serverless
adds ~200 ms per call); the same run is ~37 s locally or on an always-on container. All 300
orders were still assigned and delivered with zero double assignments and zero capacity
violations.

## 11. AI usage log

This project was built with an AI coding assistant (OpenCode) used as a pair programmer.
Kept here for transparency.

| Date | What the AI helped with | What the author did |
|---|---|---|
| 22 Dec 2026 | Initial Spring Boot skeleton, entity/repository drafts, first API contract draft | Chose the stack, reviewed the schema, rejected a separate service per endpoint |
| 22-23 Dec 2026 | Presentation/exception/rate-limit drafts, JUnit scaffolding, first simulator script | Ran and debugged the tests, found the Docker arm64 image bug, fixed the health check |
| 24-25 Dec 2026 | Documentation drafts (README, architecture), deployment scripts, Vercel/Neon checklist | Deployed to Vercel and Neon, fixed the webhook secret spelling, verified the live endpoints |
| 26 Dec 2026 | ARCHITECTURE.md and submission docs | Final review, database cleanup, 100/300 simulation and 39/39 live audit |

- **Runtime AI:** none. `/api/support/ask` uses deterministic tool calls over the database so a
  status can never be invented; there is no LLM call at request time.
- **Secrets:** generated and set manually in Vercel / Neon. No database passwords, JWT signing
  keys or tokens are committed to the repository or its history. `.env.example` contains
  placeholders only.
- **Validation:** 21 automated tests, a 100 riders / 300 orders simulator, 39 live contract
  checks, and a manual walkthrough of every endpoint.
