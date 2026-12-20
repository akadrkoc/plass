# Plass: event ticket booking

Plass (Norwegian for *seat* or *place*) is a full-stack ticketing system for theatre, concerts and comedy shows in Norway. Visitors browse what's on in Oslo, Bergen and Trondheim (including student events at OsloMet), pick seats on a live seat map, hold them for 10 minutes while they pay, and get a ticket with a QR code. Organisers create venues and events and follow sales on a dashboard.

The main engineering problem is the one every real box office has: **two people must never be able to buy the same seat**, even when they click at the same millisecond.

![Events page](docs/screenshots/events.png)

| Seat map | Checkout with seat hold |
| --- | --- |
| ![Seat map](docs/screenshots/seat-map.png) | ![Checkout](docs/screenshots/checkout.png) |
| **My tickets** | **Organiser dashboard** |
| ![My tickets](docs/screenshots/my-tickets.png) | ![Organiser dashboard](docs/screenshots/organiser-dashboard.png) |

## Features

**Ticket buyers**
- The whole interface is available in **English and Norwegian (Bokmål)**; the choice is remembered, and Norwegian browsers get Norwegian by default
- Prices in Norwegian kroner (NOK), times in Norwegian time (Europe/Oslo)
- Search upcoming events by text, city and category (paginated)
- Interactive seat map with three price tiers; refreshes every 10 seconds, and seats someone else takes drop out of your selection
- Two-step checkout: seats are **held for 10 minutes**, then paid (payment is simulated)
- Unpaid holds expire automatically and the seats go back on sale
- "My tickets" with QR codes (current holds and upcoming tickets are listed first, older ones load on demand); paid tickets can be cancelled (and refunded) until 24 hours before the show
- The seat map works with the keyboard (one tab stop, arrow keys move between seats), and the price tiers can be told apart without colour

**Organisers (ADMIN role)**
- Dashboard: revenue, tickets sold, a 14-day sales chart and the latest bookings
- Create venues with a seating plan (rows × seats per row)
- Create events (the form takes Oslo time whatever the browser's time zone is); seats are generated from the venue plan (front rows VIP, then Premium, then Standard)
- Cancel an event before it starts, which cancels and refunds every booking for it
- The event list loads more on demand

## How double booking is prevented

```mermaid
stateDiagram-v2
    [*] --> AVAILABLE
    AVAILABLE --> HELD: hold (POST /api/bookings)
    HELD --> BOOKED: pay within 10 min
    HELD --> AVAILABLE: hold expires / user releases
    BOOKED --> AVAILABLE: ticket or event cancelled
```

1. **Optimistic locking on every seat.** `Seat` has a `@Version` column, so Hibernate updates it with
   `UPDATE seats SET status = 'HELD', version = 1 WHERE id = ? AND version = 0`.
   When two transactions race for the same seat, only one UPDATE matches; the other fails with an
   `ObjectOptimisticLockingFailureException`, which the API returns as `409 Conflict` with the seat labels.
   `BookingService.holdSeats` flushes inside the method so the conflict surfaces there, not at commit.
2. **Consistent lock order.** `hibernate.order_updates=true` writes rows in primary-key order, so two
   overlapping selections can't deadlock each other.
3. **Hold, then pay.** A booking starts as `PENDING` with an `expiresAt`. A scheduled job
   (`BookingExpiryJob`) releases overdue holds. Pay, expiry and user cancel each lock the booking row
   (`SELECT ... FOR UPDATE`) and re-check its status, so "user pays" and "hold expires"
   can't both win. Cancelling an event first locks the event row, then the active bookings; a hold takes
   a share lock on its event (then the user's row), so a hold made during a cancel is either included or
   refused. Lock waits are bounded (`app.db.lock-timeout`) and answer `409 TRY_AGAIN`.
4. **Money moves once.** Because `pay()` holds the booking lock and re-checks `PENDING` before charging, a
   booking is never charged twice. Refunds only go through the outbox (see Design decisions). Per-user
   limits (3 active holds, 6 seats per event) are checked under a lock on the user's row.
5. **Proven by tests.** `BookingConcurrencyTest` starts 20 threads that try to hold the same seat at
   the same moment against a real PostgreSQL database (Testcontainers) and asserts that **exactly one**
   succeeds. Other tests there check that different seats can still be booked in parallel, that
   simultaneous pay clicks charge once, and that cancelling an event while people pay refunds every charge.

## Tech stack

| Layer | Technology |
| --- | --- |
| Backend | Java 21, Spring Boot 4, Spring Web MVC, Spring Data JPA (Hibernate 7), Bean Validation |
| Security | Spring Security 7, stateless JWT (HS256) via the OAuth2 resource server, BCrypt |
| Database | PostgreSQL 17, Flyway migrations |
| API docs | springdoc-openapi (Swagger UI) |
| Tests | JUnit 5, Mockito, AssertJ, MockMvc, Testcontainers |
| Frontend | React 19, TypeScript, Vite, React Router, Tailwind CSS 4 |
| Delivery | Docker multi-stage builds, Docker Compose, nginx, GitHub Actions CI |

## Run it

You only need Docker. Create your local config first (`.env` is git-ignored):

```bash
cp .env.example .env
# edit .env: set JWT_SECRET (generate one with: openssl rand -base64 48) and DB_PASSWORD
docker compose up --build
```

`docker compose` refuses to start while `JWT_SECRET` or `DB_PASSWORD` is empty, so there is no built-in
default secret. Then open **http://localhost:3000**. The database and API ports are bound to
`127.0.0.1` only (the frontend is on port 3000).

**Upgrading from an older checkout?** An existing `db-data` volume was seeded under the old default, so it
already contains the demo accounts, and setting `SEED_DEMO_DATA=false` does not delete them. Run
`docker compose down -v` first to start fresh (this deletes the local database). Only if you want to keep
your local data, set `DB_PASSWORD=plass` in `.env`: PostgreSQL ignores `POSTGRES_PASSWORD` once the volume exists.

**Local demo.** For demo data and one-click demo logins, set both `SEED_DEMO_DATA=true` and
`VITE_DEMO_MODE=true` in `.env` (both are `false` in `.env.example`). The accounts below exist only with
`SEED_DEMO_DATA=true`; never enable it in a real deployment.

| Account | Email | Password |
| --- | --- | --- |
| Ticket buyer | `demo@plass.dev` | `Demo1234!` |
| Organiser | `admin@plass.dev` | `Admin123!` |

Swagger UI: http://localhost:3000/swagger-ui.html (log in via `/api/auth/login`, then press **Authorize** and paste the token).

### Local development

```bash
export JWT_SECRET=$(openssl rand -base64 48) DB_PASSWORD=<same value as in .env>
# (a new JWT_SECRET per shell means tokens from an earlier run stop working after a restart)
docker compose up -d db                     # PostgreSQL only (uses DB_PASSWORD from your shell or .env)
cd backend && ./mvnw spring-boot:run        # API on http://localhost:8080 (add SEED_DEMO_DATA=true for demo data)
cd frontend && npm install && npm run dev   # UI on http://localhost:5173 (proxies /api to 8080; prefix VITE_DEMO_MODE=true for the demo logins, together with SEED_DEMO_DATA=true above)
```

Configuration is read from environment variables. Required: `JWT_SECRET` (at least 32 bytes, not a
placeholder; the backend fails to start otherwise) and `DB_PASSWORD`. Optional: `DB_URL`, `DB_USERNAME`,
`DB_LOCK_TIMEOUT` (default `10s`; give a unit such as `10s` or `500ms`, a bare number means milliseconds),
`SEED_DEMO_DATA` (default `false`) and, for the frontend build, `VITE_DEMO_MODE` (default `false`).

### Rate limits

nginx limits requests per client IP and answers `429` with a problem+json body (`code: RATE_LIMITED`) and
`Retry-After`. Defaults: general API 120/min (burst 60), `POST /api/auth/login` 10/min (burst 5),
`POST /api/auth/register` 5/min (burst 2), hold creation `POST /api/bookings` 10/min (burst 5). Override
with `NGINX_RATE_API`, `NGINX_RATE_LOGIN`, `NGINX_RATE_REGISTER`, `NGINX_RATE_HOLD` (for example `10r/m`)
and the matching `NGINX_BURST_*` variables; all are optional (see `.env.example`).

- Many users behind one IP (mobile carrier NAT, offices) share the per-IP limits. Tune them with the `NGINX_*`
  variables and watch nginx's `limit_req` warn logs.
- Docker Desktop on macOS/Windows may show every client as one gateway IP, so the limits become global there.
- If you put a proxy or load balancer in front of the frontend container, nginx sees only the proxy's IP. Add
  `set_real_ip_from <proxy CIDR>;` and `real_ip_header X-Forwarded-For;` (that CIDR only) to
  `frontend/default.conf.template`. nginx always overwrites `X-Forwarded-For` with the address it sees.

The backend adds its own limits: 5 failed logins per account in 15 minutes gives `429 LOGIN_THROTTLED`, and a
user can have 3 active holds and 6 seats per event, otherwise `409`. The per-account login throttle can be used to
keep a known account temporarily locked; this is an accepted trade-off.

### Deployment and security notes

- **Frontend container.** nginx runs as uid 101 (`nginxinc/nginx-unprivileged`) and listens on **8080 inside
  the container**; compose publishes it as `3000:8080`. Put your TLS terminator or load balancer in front and
  point it at that port. The backend runs as uid 1001. Both drop all Linux capabilities and set
  `no-new-privileges`; the database also sets `no-new-privileges` but keeps its default capabilities (its entrypoint needs them).
- **Security headers** (`frontend/security-headers.conf`, on every response including errors): a
  Content-Security-Policy, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy`,
  `Permissions-Policy`, `Cross-Origin-Opener-Policy` and `Cross-Origin-Resource-Policy: same-origin`. The CSP
  depends on the path: the app allows only its own scripts and styles (no inline code, no third-party origins);
  Swagger UI additionally allows inline styles; `/api/` allows nothing. Request bodies are limited to 64 KB
  (`413 PAYLOAD_TOO_LARGE`).
- **HSTS and HTTPS redirects belong to the TLS terminator**, not to this nginx (it only sees plain HTTP). Send
  `Strict-Transport-Security: max-age=31536000; includeSubDomains` there once HTTPS works for every subdomain.
- **JWT in localStorage (accepted risk).** The frontend keeps the login token in `localStorage`, so a script
  injection (XSS) could read it. The strict CSP above is the mitigation. Moving the token to an `HttpOnly`
  cookie (with CSRF protection) would remove the risk and is future work.
- **Health checks.** db: `pg_isready`; backend: `/actuator/health`; frontend: `/healthz` (nginx itself).
  Compose starts backend after db is healthy and frontend after backend is healthy.
- **Resources.** Fixed memory limits: db 512 MB, backend 1 GB (JVM uses at most 65% as heap and exits on
  out-of-memory so `restart: unless-stopped` replaces it), frontend 128 MB. Raise them in `docker-compose.yml`
  for a bigger machine. The backend gets 40 s to stop: Spring Boot's default graceful shutdown drains in-flight
  requests for up to 30 s (`server.shutdown=graceful`, `spring.lifecycle.timeout-per-shutdown-phase=30s`).
- **Images** are pinned by tag and digest, and Dependabot proposes weekly updates (Actions, Docker, compose,
  npm, Maven). CI also builds the stack and smoke-tests headers, rate limits and the non-root users.

## Tests

```bash
cd backend && ./mvnw verify
```

| Test | What it checks |
| --- | --- |
| `BookingConcurrencyTest` | 20 simultaneous requests for one seat: exactly one wins; simultaneous pay clicks charge once; event cancel versus holds, payments and other cancels |
| `DoubleCancelConcurrencyTest` | Parallel cancels of one ticket: exactly one wins and the charge is refunded once |
| `BookingLimitsTest` | Per-user limits: 3 active holds, 6 seats per event, replacing a hold |
| `BookingTimeBoundariesTest` | The exact millisecond a hold expires and the 24-hour cancellation cutoff, with a frozen clock |
| `BookingExpiryJobTest` | One failing hold does not stop the expiry job from releasing the others |
| `BookingRefundTest` | Refunds only after a cancel is saved; a charge is refunded when pay rolls back |
| `RefundOutboxTest` | The refund outbox: retries with backoff, one refund per charge, give-up after 10 attempts |
| `LockTimeoutTest` | A request that cannot get a database lock quickly answers `409 TRY_AGAIN` instead of hanging |
| `LoginThrottleApiTest` | 5 failed logins per account give `429 LOGIN_THROTTLED`, the same for unknown emails |
| `AdminRolesApiTest` | Every `/api/admin` route: 401 without a token, 403 for a plain user; a demoted or deleted admin with a still-valid token gets 403 |
| `ApiErrorCodesTest` | Every error is problem+json with a stable `code` |
| and more | State machine and service unit tests, auth, events, pagination, seeding, payment gateway |

Integration tests use Testcontainers, so Docker must be running. Without Docker they are skipped and
only the unit tests run. CI runs everything on every push and fails if any test is skipped.

```bash
cd frontend && npm run lint && npm run build
```

## API overview

| Method | Path | Access | Purpose |
| --- | --- | --- | --- |
| POST | `/api/auth/register`, `/api/auth/login` | public | Get a JWT |
| GET | `/api/auth/me` | user | Current user |
| GET | `/api/events?q=&city=&category=&page=&size=` | public | Search upcoming events |
| GET | `/api/events/{id}`, `/api/events/{id}/seats` | public | Event details and seat map |
| GET | `/api/events/booking-rules` | public | Booking limits: seats per booking and per user per event, hold duration, cancellation cutoff |
| POST | `/api/bookings` | user | Hold seats (`{eventId, seatIds}`) |
| GET | `/api/bookings?page=&size=`, `/api/bookings/{id}` | user | My bookings (active first, then newest first; paginated: default 20, max 50) |
| POST | `/api/bookings/{id}/pay`, `/api/bookings/{id}/cancel` | user | Pay or cancel |
| GET | `/api/admin/dashboard`, `/api/admin/events?page=&size=`, `/api/admin/venues` | admin | Sales figures; event list is paginated; venues |
| POST | `/api/admin/venues`, `/api/admin/events`, `/api/admin/events/{id}/cancel` | admin | Manage the programme |

Admin routes need an `ADMIN` role in the token **and** in the database, which is re-checked on every request: a demoted or deleted admin gets `403` even with a still-valid 8-hour token.

Errors follow [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem details plus a stable `code`:

```json
{ "status": 409, "title": "Conflict", "code": "SEATS_UNAVAILABLE",
  "detail": "Sorry, these seats were just taken: C7", "seats": ["C7"] }
```

## Project structure

```
backend/src/main/java/com/plass
├── auth       register, login, JWT issuing
├── user       User entity and repository
├── venue      venues and seating plans
├── event      events, seats, search (Specifications), seat layout
├── booking    holds, payment, cancellation, expiry job   <- the core
├── payment    PaymentGateway port + simulated implementation
├── admin      organiser endpoints and dashboard queries
├── common     error handling, pagination DTO
├── config     security, OpenAPI, clock, password encoder
└── seed       demo data for an empty database

frontend/src
├── api        typed API client and response types
├── auth       auth context and route guards
├── i18n       English and Norwegian texts, language switch, NOK and Oslo-time formatting
├── components seat map, ticket, sales chart, layout
└── pages      events, event detail, checkout, tickets, organiser pages
```

The backend is organised **by feature** rather than by layer, so everything about bookings lives in one
package. Entities hold their own rules (`Booking.hold()`, `confirm()`, `cancel()`, `expire()`), and
services coordinate transactions.

## Design decisions

- **Flyway owns the schema**, Hibernate only validates it (`ddl-auto: validate`).
- **Open Session in View is off**, so all entity-to-DTO mapping happens inside service transactions.
- **No N+1 queries** on list pages: `@EntityGraph` fetches venues together with events, seat counts
  for a whole page come from one `GROUP BY` query, and lazy collections load in batches.
- **Prices are copied into booking items**, so old tickets keep their price if an event's prices change.
- **Time comes from an injected `Clock`**, so tests can jump forward 11 minutes to expire a hold.
- **Other users' bookings return 404, not 403**, so the API doesn't reveal that they exist.
- **Translations live in the frontend.** The API returns stable error `code`s (and, for validation errors,
  the failed constraint per field in `errorCodes`), and the React app turns them into English or Norwegian text.
  `nb` is typed against the English dictionary, so a missing translation fails the build.
- **The payment provider sits behind an interface** (`PaymentGateway`), so a real provider can replace
  the simulation without touching booking logic.
- **Refunds go through a durable outbox** (`refund_requests`). A cancel writes one row per charge in the
  same transaction, tries it right after commit, and a scheduled job retries with backoff (`app.refund.*`)
  until it is `DONE`, or `FAILED` after 10 attempts. A payment that rolls back after charging is recorded
  there too and refunded unless the charge was stored. Reopen a `FAILED` row with
  `update refund_requests set status = 'PENDING', attempts = 0, next_attempt_at = now() where id = ?`.

## Possible next steps

- Distributed lock for the expiry job (e.g. ShedLock) when running several instances
- Real payment provider with webhooks and idempotency keys
- Push seat updates over WebSocket or Server-Sent Events instead of polling
- Refresh tokens in an httpOnly cookie instead of a token in `localStorage`
- E-mail tickets via an outbox table and a background worker
