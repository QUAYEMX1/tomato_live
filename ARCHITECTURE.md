# Tomato Live - Architecture

Order dispatch and live tracking backend for a food-delivery marketplace.
One Spring Boot deployable; HTTP only records state, a queue-driven worker does the matching.

- Stack: Java 17, Spring Boot 3.4, Spring Data JPA, Spring Security (JWT), H2 or PostgreSQL, SSE.
- Entry points: `POST /api/orders`, order status transitions, rider pings/offers/accept, SSE tracking,
  signed payment webhook, grounded support endpoint, eval hooks at `/api/eval/*`.
- API docs: `/docs` (OpenAPI 3 / Swagger UI).

## 1. High-level diagram

```mermaid
flowchart LR
    C[Customer] -->|POST /api/orders| API
    R[Restaurant] -->|POST /api/orders/:id/status| API
    D[Rider device] -->|POST /api/riders/:id/location| API
    D -->|GET offers + accept| API
    API -->|JWT, validation, errors| API
    API -->|@Transactional| DB[(Orders, offers, riders, events)]
    API -->|READY enqueues| Q[[Dispatch queue]]
    Q --> W[Worker threads]
    W -->|nearest within radius| GEO[(LocationStore grid)]
    W -->|order row lock + capacity claim| DB
    W -->|offer 30 s| DB
    D -->|accept| DB
    API -->|SSE snapshot/status/location/eta| C
    P[Payment provider] -->|HMAC webhook| API
```

Nothing is assigned inside the HTTP request. `POST /status -> READY` commits, then puts the
order id on an in-process queue; workers perform matching. A reconciler re-queues orders that
lost their offer; an expiry sweep enforces the 30-second window.

## 2. Modules

| Package | Responsibility |
|---|---|
| `api` | Controllers only: auth, request DTO, call one service, return a view |
| `domain` | JPA entities plus the state-machine enums (`OrderStatus`, `OfferStatus`, `PaymentStatus`) |
| `repo` | Spring Data repositories; pessimistic locks and atomic capacity updates |
| `service` | Business rules: orders, offers, dispatch, riders, payments, support, ETA, SSE, views |
| `service.geo` | `LocationStore`: in-memory grid index and nearest-rider search |
| `security` | JWT issue/parse, filter, `Auth` role helpers |
| `web` | Request records, error envelope, rate-limit filter |
| `config` | Security chain, OpenAPI, typed properties, demo seed |

## 3. Request flow

1. `JwtAuthFilter` reads `Authorization: Bearer ...` (or `?token=` for SSE), verifies the
   signature and puts `AuthPrincipal(id, role)` in the security context.
2. `RateLimitFilter` applies a token bucket per caller and endpoint class.
3. The controller validates input, calls a `@Transactional` service method.
4. The service applies rules under database row locks, writes audit events, and schedules
   side effects with `AfterCommit` (SSE publish, dispatch enqueue).
5. `OrderViewService` builds the snake_case JSON response (always `id`, `status`, `total`).

All errors use one envelope:

```json
{"error": {"code": "ILLEGAL_TRANSITION", "message": "...", "details": {"from": "PLACED", "to": "DELIVERED"}}, "path": "...", "timestamp": "..."}
```

## 4. Data model

| Table | Key columns | Notes |
|---|---|---|
| `orders` | id, customer_id, restaurant_id, rider_id, status, payment_status, total, pickup/drop lat/lng, items_json, idempotency_key unique, request_hash, dispatch_attempts, last_offer_at, surge | Unit of concurrency |
| `offers` | id, order_id, rider_id, status, expires_at, distance_meters, surge, batched | A pending offer reserves one rider slot |
| `riders` | id, capacity, active_orders, reserved_orders, online, last_seen_at | `active + reserved <= capacity` is the invariant |
| `restaurants`, `customers` | id, name, lat, lng | Created by eval hooks / demo seed |
| `order_events` | order_id, type, actor, message, created_at | Timeline for tracking and support |
| `payment_events` | event_id unique, type, order_id, amount | Replay defence |

Indexes: order status, order rider, offer order/rider, event order, offer status+expiry.

## 5. Order state machine

```
PLACED --restaurant--> ACCEPTED --restaurant--> READY --rider--> PICKED_UP --rider--> DELIVERED
   |                       |                       |
   +------ cancel ---------+-----------------------+--> CANCELLED   (never after PICKED_UP)
```

`OrderStatus.canTransitionTo` is the single source of truth. Every transition locks the order
row (`SELECT ... FOR UPDATE`), checks the transition, authorises the actor, then writes status,
timestamps and an audit event.

Role rules: restaurant owns ACCEPTED/READY; assigned rider owns PICKED_UP/DELIVERED;
customer/restaurant/assigned rider may cancel before pickup; admin may do anything.

## 6. Dispatch and concurrency

Worker loop:

1. Pop the highest-surge READY order from the priority queue.
2. `LocationStore.nearest(pickup, 5 km, limit 60, maxAge 60 s)`.
3. Filter riders that are online, have a free slot, and were not already offered this order.
   Rank by distance, with a batching bonus for a rider already carrying a nearby order.
4. For each candidate, call `OfferService.tryOffer` until one offer is created, else record a
   dispatch failure (backoff via `last_offer_at` and `dispatch_attempts`).

Invariants, all enforced by the database:

- **One rider per order** - `tryOffer` and `accept` lock the order row; `rider_id` is only set
  if still null; `accept` cancels every other PENDING offer for that order.
- **One live offer per order** - checked under the same order lock.
- **Never over capacity** - a slot is claimed with one atomic statement:
  ```sql
  UPDATE riders SET reserved_orders = reserved_orders + 1
  WHERE id = ? AND online = true AND active_orders + reserved_orders < capacity;
  ```
  Zero rows updated means "no slot"; the candidate is skipped. Accept converts the reservation
  into an active order; expiry/rejection releases it.
- **A late accept never assigns** - expiry is checked before status/assignment, even if the
  sweeper already expired the offer. Response: `409 OFFER_EXPIRED`.
- **Exactly-once assignment** - the loser receives `409 ORDER_ALREADY_ASSIGNED`.

## 7. Location store

`service.geo.LocationStore` is the "Redis GEO or similar" layer:

- 0.01 degree cells (~1.1 km); `cellKey = (latCell << 32) ^ lngCell`.
- Ping = O(1) map update plus grid membership; no database write.
- Nearest = scan the cell rings covering the radius, filter by exact haversine distance and
  freshness, sort, limit.
- Database touch only on online transition and at most every 10 s for `last_seen`.
- 60 s without a ping means offline; a 5 s sweep flips `riders.online`, and dispatch ignores
  stale pins even before that.

Redis GEO can replace this class without changing callers. 50k riders pinging every 5 s is
10k map writes/s, not 10k transactions.

## 8. Realtime tracking and ETA

`GET /api/orders/:id/track?token=<jwt>` (SSE, because browser `EventSource` cannot set headers).
`TrackingService` keeps emitters per order and sends:
`snapshot`, `status`, `rider_assigned`, `rider_location`, `eta`, `payment`.
Heartbeat every 15 s; stream closes on DELIVERED/CANCELLED. Publishes happen after commit.

`EtaService` uses real geometry and the rider's last ping: rider -> restaurant -> customer at
~25 km/h plus pickup dwell; before assignment restaurant -> customer plus prep time. Recomputed
on every ping.

## 9. Payments

`X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`, verified with a
constant-time compare. Timestamp window 300 s. `payment_events.event_id` is unique, so a replay
is `409 DUPLICATE_EVENT` and never applied twice. Handler locks the order
(`findByIdForUpdate`), marks PAID/FAILED, records the event and audit entry.

Gating: `ACCEPTED` requires `payment_status = PAID`. In `PAYMENTS_MODE=webhook` the order stays
PENDING until the signed webhook arrives. In `PAYMENTS_MODE=mock` the mock checkout is treated
as paid at order creation (so the dispatch simulator does not depend on the payment provider),
but no unpaid order can ever be accepted.

## 10. Support agent

`POST /api/support/ask` is a deterministic tool-calling loop over real data:
`find_order`, `get_order_status`, `get_rider_location`, `estimate_eta`, `diagnose_delay`,
`get_order_timeline`. Unknown order -> `grounded: false` and no status field. Delay codes:
PAYMENT_PENDING, RESTAURANT_NOT_ACCEPTED, RESTAURANT_PREPARING_SLOW, NO_RIDER,
RIDER_LOCATION_STALE, TRAFFIC_OR_ROUTE, ORDER_CANCELLED, NONE. The same classifier powers
`GET /api/support/ops/delays`.

## 11. Bonus features

- **Batching**: a candidate already carrying an order whose pickup is within 2 km gets a score
  bonus; the offer is flagged `batched`, capacity still caps the load.
- **Surge**: `min(2.0, 1 + 0.25 * waiting_ready / available_riders)`, stored on the order/offer
  and used as the dispatch queue priority.
- **Rate limiting**: token bucket per caller and endpoint class, `429 RATE_LIMITED` + Retry-After.

## 12. Deployment

- One Docker image (multi-stage Maven/Temurin 17). `docker compose up` runs API + PostgreSQL.
- Vercel container runtime: functions run in `sin1`; Neon Postgres gives a shared database across
  serverless instances; a cron pings `/actuator/health` every 3 minutes to avoid scale-to-zero.
  `EVAL_HOOKS_ENABLED=true` exposes the actor factory.
- An always-on host (Render/Fly) or a local JVM is the right place for the 100-rider simulator:
  serverless per-call overhead (~200 ms) makes 300 orders take minutes there.

## 13. Known trade-offs / limitations

- Dispatch queue and location index are in-process. Correct for one instance; multi-instance
  needs Redis Streams/Kafka and a shared geo store. Database row locks still prevent double
  assignment across instances.
- SSE fan-out and rider locations are per instance; a shared pub/sub would be needed for
  multi-instance live tracking.
- Offers are pulled by riders (`GET /offers`); a production rider app would hold a WebSocket.
- Location data is ephemeral by design (like Redis GEO with TTL); orders live in the database.
- Support is deterministic tool calling, not an LLM, to guarantee grounding. The interface is a
  single seam for an LLM planner.
- Vercel cold starts return 503 for ~20 s after 5 minutes idle; the cron mitigates it.
- Vercel measured: 300/300 orders assigned and delivered, 0 double assignments, 0 capacity
  violations, but 13 minutes total. The same run is ~37 s on a local/persistent instance.

## 14. Testing

- `mvn test` - 21 tests: dispatch race (20 riders x 2 slots, 40 orders, 8 threads), late accept,
  payment forgery/replay/expiry/gating, API contract and idempotency, location grid, batching,
  offline sweep, rate limiting.
- `python3 scripts/simulate.py --riders 100 --orders 300` - live end-to-end load and invariant
  report (double assignment, capacity, delivery failures).
- Live audit: 39/39 contract checks against the deployed URL.
