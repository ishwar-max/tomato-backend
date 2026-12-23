# Tomato backend (Java 21 + React UI) — Eclipse project

Food-delivery backend for ~50k orders/day in one city: order API, **async dispatch worker (queue + worker threads)**, rider location ingestion,
SSE live tracking with ETA, signed payment webhook, tool-grounded AI support, plus a small React control-room UI.

**Zero external dependencies**: plain JDK 21 (`com.sun.net.httpserver`, `java.net.http`, `javax.crypto`). No Maven/Gradle download needed, so it imports and runs anywhere a JDK 21 exists.

## Import into Eclipse
1. Install a JDK **21** (Eclipse: *Window → Preferences → Java → Installed JREs* must point to it).
2. *File → Import… → General → **Existing Projects into Workspace*** → select this folder → Finish. (`.project` / `.classpath` are included.)
3. Run: right-click `Tomato Server.launch` → *Run As → Tomato Server* (sets `ENABLE_EVAL=1`). Or open `src/main/java/tomato/Main.java` → *Run As → Java Application* and add environment variable `ENABLE_EVAL=1` in *Run Configurations → Environment*.
4. Open **http://localhost:3000/app/** (React UI) and **http://localhost:3000/docs** (OpenAPI).
5. Tests: `Tomato Tests.launch` (13 integration tests). Simulator: start the server first, then `Tomato Simulator.launch`.

Command line instead: `./run.sh` (Linux/macOS) or `run.bat` (Windows). Tests: `./build.sh && java -cp out tomato.TestRunner`.
Simulator: `java -cp out tomato.Simulator http://localhost:3000 300 100 120 150` (orders, riders, window seconds, rider km/h).
Docker: `docker build -t tomato . && docker run -p 3000:3000 -e ENABLE_EVAL=1 tomato`.

Environment variables: `PORT` (3000), `ENABLE_EVAL=1` (turns on the test hooks), `WEBHOOK_SECRET` (default `whsec_aiopen_r2_test`), `JWT_SECRET` (**set it in production**),
`ADMIN_EMAIL`/`ADMIN_PASSWORD`, `OFFER_TTL_MS` (30000), `RIDER_OFFLINE_MS` (60000), `ANTHROPIC_API_KEY`/`SUPPORT_MODEL` (optional LLM for support).

## Layout (`src/main/java/tomato`)
| Class | Responsibility |
|---|---|
| `Main`, `Http`, `Routes` | server bootstrap, router + error envelope + SSE hand-off, all endpoints |
| `Orders` | idempotent creation, state machine (M2) |
| `Payments` | HMAC-verified, idempotent webhook (M6) |
| `Locations`, `LocationIndex` | ping ingestion, grid index, offline sweeper (M3) |
| `Dispatch` | delay-queue + worker threads, offers, accept/decline, capacity (M4) |
| `Tracking` | ETA + Server-Sent Events gateway (M5) |
| `Support` | AI support tools + delay classifier (M7) |
| `Auth`, `Json`, `Util`, `Model`, `Config`, `Ctx` | JWT/PBKDF2, JSON, validators, domain objects, config, wiring |

`src/test/java/tomato`: `TestRunner` (G1 tests incl. race/load) and `Simulator` (G2). `src/main/resources`: `openapi.json`, `docs.html`, `web/` (React UI, no build step; React comes from cdnjs so the *browser* needs internet).

## API (OpenAPI at `/docs`)
`POST /api/auth/register|login` · `POST /api/orders` (header `Idempotency-Key` required) · `GET /api/orders/:id` · `POST /api/orders/:id/status` ·
`GET /api/orders/:id/track` (SSE) · `POST /api/riders/:id/location` · `GET /api/riders/:id/offers` · `POST /api/riders/:id/offers/:offerId/accept|decline` ·
`POST /api/payments/webhook` · `POST /api/support/ask` · `GET /api/ops/delays` (admin) · `POST /api/eval/actors` (test hook) · `POST /api/eval/mock-pay` (mock provider, eval only).

Every error: `{"error":{"code","message","details?","request_id"}}`. Order JSON: `id, status, total, payment_status, rider_id, rider_location, eta_seconds, ...`.

**State machine:** `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, `CANCELLED` allowed from PLACED/ACCEPTED (customer), PLACED/ACCEPTED/READY (restaurant), any pre-pickup state (admin).
Restaurant does ACCEPTED/READY; the *assigned* rider does PICKED_UP/DELIVERED. Illegal → `409 ILLEGAL_TRANSITION`. A verified `payment.succeeded` moves PLACED→ACCEPTED; a restaurant ACCEPTED before payment gets `402`.
`READY` only **enqueues** a dispatch job.

**SSE** `GET /api/orders/:id/track?access_token=<jwt>` (or `Authorization` header). Unnamed `data:` messages (works with `EventSource.onmessage`):
`{type: snapshot|status|location|eta, order_id, status, rider_id, rider_location:{lat,lng,updated_at}|null, eta_seconds, eta_at, ts}`. `location` fires on every rider ping with a recomputed ETA; the stream closes after DELIVERED/CANCELLED.

**Webhook** `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret,"<t>.<raw body>")>`: forged/missing → 401, timestamp older than 5 min → 401 (replay), same event id again → `200 {duplicate:true}` with no second effect, amount mismatch → 422.

## Walkthrough answers
**How do you prevent double assignment?** All state for one order is guarded by that order's `ReentrantLock`; dispatch, accept, timeout, decline, cancel all take it.
(1) `Order.liveOffer` — at most one PENDING offer per order, checked and set under the lock. (2) Accept re-checks `status == READY && riderId == null` under the lock before assigning, so even if two offers somehow existed, only the first accept can win.
(3) Capacity is guarded by the per-rider lock and enforced twice: when **offering** (`assigned + live offers < capacity`, i.e. capacity is *reserved*) and when **accepting** (`assigned < capacity`).
(4) Lock order is always **order → rider** (never reversed), so no deadlocks. Verified with real threads: 40 parallel accepts, 200 parallel dispatch jobs for one order, and a 60-rider/150-order concurrent run.

**What if a rider accepts after the timeout?** Each offer has `expiresAt = now + 30 s` plus an `OFFER_TIMEOUT` job. Accept checks the clock itself (does not rely on the worker): late → `409 OFFER_EXPIRED`, nothing is assigned, the offer is marked EXPIRED and the order is re-dispatched immediately
to the next-nearest rider (riders who already timed out/declined are tried last). If the worker expired it first, the answer is identical. Re-accepting by the same rider is idempotent.

**How do location writes scale?** A ping is an O(1) lock-free update of an in-memory grid index (`ConcurrentHashMap` + per-cell sets; the rider only changes cell when it crosses ~1 km). No disk/DB write per ping, no global lock.
Nearest queries scan only cells overlapping the search radius. 100k riders × 1 ping/5 s = 20k updates/s, trivial for one JVM. Silent riders (>60 s) are swept every 5 s: marked OFFLINE, removed from the index, never offered; the next ping restores them.
Per-rider token-bucket rate limit (429) guards against buggy clients. To scale out: back `LocationIndex` with Redis GEO and the queue with a shared broker.

## AI support (M7)
`POST /api/support/ask {question, order_id?}` (defaults to the customer's latest order). The assistant learns about orders **only** through 4 read-only tools (`get_order_status`, `get_live_tracking`, `get_order_timeline`, `classify_delay`) that enforce ownership; all calls are returned in `tool_calls`.
Without `ANTHROPIC_API_KEY` a deterministic router calls the same tools and templates the answer from their output (never invents a status). With a key, Claude runs a tool-use loop (**implemented but not exercised against the live API in my sandbox**).
Delay reasons for ops: `PAYMENT_PENDING, RESTAURANT_PREP_DELAY, NO_RIDER_AVAILABLE, RIDER_OFFLINE, RIDER_PICKUP_DELAY, TRANSIT_DELAY, ON_TIME` (`GET /api/ops/delays` aggregates).

## Bonus
Batching (rider may carry up to `capacity` orders; same-area bonus in scoring) · surge-aware radius widening (×2 after 3 failed attempts, ×4 after 8) · rate limiting (pings, order creation).

## Honest limits
- **State is in memory**: a restart loses orders/users. This build avoids all external libraries so it runs anywhere; I could not download a JDBC driver/Spring in my sandbox (Maven Central was blocked). The service layer is isolated (`Ctx` maps), so replacing them with Postgres via JDBC is the natural next step.
- Single node (in-process queue, SSE hub, location index).
- A rider who goes offline while holding an order keeps it (flagged `RIDER_OFFLINE` by support/ops); no automatic reassignment. ETA uses a constant-speed model.
- The React UI could not be opened in a real browser in my sandbox (CDN not reachable there); its JavaScript syntax is checked and the server routes it uses are covered by the tests.
- The Eclipse `.launch` files and import steps were written to Eclipse's standard format but not tested in Eclipse itself; the code is built and tested with plain `javac`/`java` 21.
