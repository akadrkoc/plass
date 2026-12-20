# Plass: project guide for Claude Code

Plass is a full-stack ticketing app for theatre, concerts and comedy in Norway. Users pick seats on a
live seat map, hold them for 10 minutes, pay (simulated), and get a QR ticket. Organisers (ADMIN) manage
venues and events, see a sales dashboard, and can cancel an event, which refunds every booking for it.
The UI is in English and Norwegian (Bokmål); prices are NOK, times Europe/Oslo.

The core problem: **two people must never get the same seat, and money must never move twice.**

## Architecture

```
backend/   Java 21, Spring Boot 4 (Web MVC, Data JPA / Hibernate 7, Validation, Security 7, Actuator)
           PostgreSQL 17, Flyway, springdoc-openapi. Tests: JUnit 5, Mockito, AssertJ, MockMvc, Testcontainers
frontend/  React 19, TypeScript, Vite, React Router, Tailwind CSS 4. No test runner; lint + type check only
docker-compose.yml   db (postgres) + backend (:8080) + frontend (unprivileged nginx, :3000 → 8080; proxies /api,
                     rate limits, CSP and security headers); images pinned by digest, healthchecks, memory limits
.github/workflows/ci.yml   backend: ./mvnw -B verify, then fails if any test was skipped   frontend: npm ci, lint,
                           build   images: compose smoke test (health, headers, 429, 413)
.github/dependabot.yml     weekly updates for actions, Docker images, npm and Maven
scripts/pay-race.sh   manual double-pay check against a running stack
```

Backend packages (`backend/src/main/java/com/plass/`), one package per feature:

| Package | Contents |
| --- | --- |
| `auth` | register/login, `TokenService` (HS256 JWT, 8h, issuer `plass`) |
| `config` | `SecurityConfig` (stateless, OAuth2 resource server, `roles` claim → `ROLE_*`), `AdminAuthorizationManager` (`/api/admin/**` needs ADMIN in the token *and* in the database, re-read per request; deny → 403), `JwtProperties`, `AppConfig` (Clock etc.) |
| `booking` | `Booking` (`@Version`), `BookingService` (hold → pay → cancel), `BookingExpiryJob`, `BookingRepository` |
| `event` | `Event`, `Seat` (`@Version`), `SeatLayout` (tiers from venue plan), search specs |
| `payment` | `PaymentGateway` (simulated), refund outbox: `RefundOutbox`, `RefundClaims`, `RefundProcessor`, `RefundRetryJob`, `RefundListener` (`AFTER_COMMIT`) |
| `admin` | dashboard, organiser event management, cancel event |
| `venue`, `user` | venues with rows × seats, users with roles |
| `seed` | `DemoDataSeeder` (`app.seed.enabled` / `SEED_DEMO_DATA`) |
| `common` | `ApiException` (status + stable `code`), `GlobalExceptionHandler` (RFC 9457 problem details) |

Frontend (`frontend/src/`): `pages/` (Events, Event + seat map, Checkout, MyTickets, Auth, `admin/`),
`components/` (SeatMap, Countdown, SalesChart, TicketStub, Feedback, Layout…), `api/` (`client.ts` fetch
wrapper → `ApiError` with `code`, `endpoints.ts`, `types.ts`), `auth/`, `i18n/` (`messages.ts`, `format.ts`).

## Conventions

- **Errors:** throw `ApiException.notFound / badRequest / conflict(code, message)`. `code` is a stable
  UPPER_SNAKE identifier the frontend switches on (`HOLD_EXPIRED`, `EVENT_CLOSED`, `BOOKING_NOT_PENDING`…).
  Never rename an existing code without updating the frontend.
- **Transactions:** `@Transactional` on service methods, `readOnly = true` for queries. Controllers hold no
  logic. `open-in-view` is off: load what a response needs inside the service.
- **Time:** always `Instant.now(clock)` with the injected `Clock`; never `Instant.now()`. Tests use `MutableClock`.
- **Schema:** owned by Flyway (`db/migration/V<n>__*.sql`); Hibernate is `ddl-auto: validate`.
  Never edit an applied migration; add a new one.
- **Config:** business limits live in `app.booking.*` (`hold-duration: 10m`, `max-seats-per-booking: 6`,
  `cancellation-cutoff: 24h`, `max-active-holds-per-user: 3`, `max-seats-per-user-per-event: 6`) via `BookingProperties`; don't hard-code them.
- **Comments** explain *why* (lock choice, race being prevented), in plain English.
- **Frontend text:** every user-visible string goes in `i18n/messages.ts` for both `en` and `nb`.
  `nb` is typed as `Messages`, so a missing key fails `npm run build`.
- **Style:** small, focused changes. No new abstraction layers, frameworks or dependencies without a reason.

## Critical business invariants

Breaking any of these is a release blocker. Each has a test; keep it green and never weaken it.

1. **A seat is never sold twice.** `Seat` has `@Version`; `holdSeats` flushes inside the method so the
   conflict becomes `409` there. `hibernate.order_updates=true` gives a consistent lock order (no deadlocks).
2. **A booking is never charged twice.** `pay()` loads the booking with `findByIdForUpdate`
   (`PESSIMISTIC_WRITE`) and re-checks it is `PENDING` before charging. If the transaction rolls back
   after a successful charge, `RefundChargeOnRollback` (registered as the very next statement after the
   charge) records the charge in the refund outbox (`PAY_NOT_COMMITTED`) on `STATUS_ROLLED_BACK` and
   `STATUS_UNKNOWN`. It never refunds directly: the outbox refunds only if the charge was not stored
   (Spring also reports a lost commit ack as rolled back; that row ends `KEPT`).
3. **A charge is never refunded twice, never refunded while it is kept, and never refunded for a
   rolled-back cancel.** Every refund goes through the `refund_requests` outbox: one row per charge
   (`UNIQUE (transaction_id)`; a booking can have several, e.g. a rolled-back charge and the one that later
   succeeded). Cancels write the row in the cancel transaction (upsert, never a duplicate-key error), so a
   rolled-back cancel leaves none. `RefundClaims.claim` decides in its own committed transaction (booking
   locked; refund only if the booking does not hold the charge as `CONFIRMED`; sets a lease),
   `RefundProcessor` calls `gateway.refund` outside any transaction, then marks the row `DONE`.
   `RefundListener` tries at once `AFTER_COMMIT` (waiting for the booking lock, bounded by
   `app.refund.first-attempt-lock-timeout`); `RefundRetryJob` and the pay hook skip a locked booking. The
   job retries with backoff until `DONE` or `FAILED`. Writes from `afterCompletion`/`AFTER_COMMIT` must be
   `REQUIRES_NEW`; never run a cancel in `REQUIRES_NEW` under a transaction holding that booking's lock.
   `PaymentGateway.refund` must be idempotent per transaction id (covers a crash between the refund and
   the `DONE` mark). User cancel locks the booking (`findByIdForUpdate`), so a second cancel
   gets `NOT_CANCELLABLE`. Never put an `AFTER_ROLLBACK` listener on `RefundRequested`.
4. **Closed events accept no payments.** `pay()` checks `event.isOpenForBooking(now)` (cancelled or started)
   → `409 EVENT_CLOSED`, before calling the gateway.
5. **Holds expire after 10 minutes.** `BookingExpiryJob` expires each overdue hold in its own transaction
   via `BookingService.expireHold` (locked re-check), so one conflict never rolls back the batch.
6. **Users can cancel until 24 hours before the event** (`cancellation-cutoff`).
7. **Event cancellation** first locks the event row with a real `FOR UPDATE`
   (`EventRepository.findByIdForUpdate`, native query), so concurrent cancels and new holds wait. It then
   locks active bookings (`findActiveByEventIdForUpdate`), waits for in-flight payments, cancels everything
   and refunds every charge. It is refused once the event has started (`409 EVENT_ALREADY_STARTED`).
   **Any code that inserts a booking must first take `findByIdForShare` on its event, then the user's row
   (`UserRepository.lockForHold`, `FOR NO KEY UPDATE NOWAIT`)** (as `holdSeats` does, as its first two DB
   statements); otherwise a booking created during a cancel can be missed.
   **Global lock order: event → user → booking → refund_request / seat.** Only `holdSeats` takes the user lock, and it never waits for it (NOWAIT). A `refund_requests` row is only locked
   by a transaction that already holds its booking's lock, or by a single statement holding no other lock.
   `pay`, expiry and user cancel start at the booking
   (`findByIdForUpdate`) and never lock the event; never add an event lock after a booking lock. Every lock
   wait is bounded by `app.db.lock-timeout` (Postgres `lock_timeout`, set per connection by Hikari,
   default 10s) and surfaces as `409 TRY_AGAIN` (the expiry job logs it and retries on the next run).

8. **Per-user hold limits** (`app.booking.max-active-holds-per-user: 3`, `max-seats-per-user-per-event: 6`)
   are checked in `holdSeats` under the user lock: a new hold on the same event replaces the previous one
   (locked with `findPendingByUserAndEventForUpdate`, so it waits for that hold's payment); unexpired holds on
   other events that have not started count toward `409 HOLD_LIMIT_REACHED`; confirmed seats plus the new hold
   count toward `409 SEAT_LIMIT_REACHED`. A second concurrent hold by the same user gets `409 TRY_AGAIN`.
9. **Rate limits:** nginx limits per client IP (`frontend/default.conf.template`, `NGINX_*` env, `429
   RATE_LIMITED`) and overwrites `X-Forwarded-For`; `LoginThrottle` allows 5 failed logins per account
   (normalised email) per 15 min (`app.auth.login-throttle.*`, `429 LOGIN_THROTTLED` with `Retry-After`),
   in memory, single instance; when its map is full it stops tracking new emails (fails open; nginx still
   limits per IP). Unknown emails are throttled and hashed the same way (no account probing), and the
   login lookup must use exactly the throttle key (the normalised email), never a case-insensitive match.

Concurrency proof lives in `BookingConcurrencyTest`, `DoubleCancelConcurrencyTest`, `BookingLimitsTest`,
`BookingTimeBoundariesTest` (exact expiry and cutoff instants), `LoginThrottleApiTest`, `BookingExpiryJobTest`, `BookingRefundTest`,
`LockTimeoutTest`, `RefundOutboxTest`, `RefundOutboxLockTimeoutTest`.

## Build and test commands

```bash
# Backend (from backend/)
./mvnw test                          # all tests
./mvnw test -Dtest=BookingServiceTest   # one class; -Dtest='Class#method' for one method
./mvnw -B verify                     # what CI runs

# Frontend (from frontend/)
npm ci
npm run lint                         # eslint
npm run build                        # tsc -b (type check, incl. translation completeness) + vite build
npm run dev                          # dev server

# Whole stack (needs a .env: cp .env.example .env, then set JWT_SECRET and DB_PASSWORD)
docker compose up --build            # http://localhost:3000, Swagger at /swagger-ui.html
```

`JWT_SECRET` and `DB_PASSWORD` have no defaults: the backend refuses to start without them, and with a
`JWT_SECRET` that is blank, shorter than 32 bytes, or contains `change-me`. Demo data (`SEED_DEMO_DATA`) and
the demo logins (`VITE_DEMO_MODE`, build-time) are off unless `.env` turns them on. Integration tests set
their own `app.jwt.secret` in `IntegrationTest`; never add a default secret back to `application.yml`.

**Docker is required for integration tests.** `IntegrationTest` uses
`@Testcontainers(disabledWithoutDocker = true)`: without Docker those tests are **skipped, not failed**,
and Maven still reports success (CI fails on any skipped test, but locally you must check). If `docker` is not on PATH with Docker Desktop on macOS, it lives in
`/Applications/Docker.app/Contents/Resources/bin`; start Docker with `open -a Docker`.
Always check the skipped count before reporting results:

```bash
grep -h "Tests run" target/surefire-reports/*.txt
```

## Agents (`.claude/agents/`)

| Agent | Model | Edits files? | Use for |
| --- | --- | --- | --- |
| `backend-engineer` | sonnet | yes: `backend/src/main/**` | Spring endpoints, services, JPA, migrations |
| `frontend-engineer` | sonnet | yes: `frontend/src/**` | pages, components, seat map, checkout, i18n |
| `test-engineer` | sonnet | yes: `backend/src/test/**` | unit, integration, concurrency tests |
| `devops-engineer` | sonnet | yes: Docker, compose, nginx, CI | build/deploy config, env vars, health checks |
| `security-auditor` | opus | **no** | auth, JWT, roles, OWASP, secrets, rate limiting |
| `concurrency-specialist` | opus | **no** | locking, transactions, races, money flows |
| `code-reviewer` | opus | **no** | reviewing a diff before commit |

The read-only agents have no Edit/Write tools. They keep Bash for `git diff`/`log`/`show` and `grep`;
their prompts allow only read-only commands.

### Delegation rules

- **File ownership:** each editing agent only touches its own area (column above). A change that needs
  both backend and frontend is split into two sequential tasks, never two agents on the same file.
- **Never run two editing agents in parallel on overlapping files.** Read-only agents may run in parallel
  with each other and with editing agents working on *other* files (see "Ordering and parallelism" below).
  Builds and tests share `backend/target` and `frontend/dist`,
  so only one agent at a time may run `./mvnw` or `npm run build`. Read-only agents run them only when
  the caller asks.
- **Money and seat flows** (`booking/`, `payment/`, `admin/AdminService` cancel, `Seat`, `Booking`, locking
  queries): `concurrency-specialist` reviews the design *before* implementation and the diff *after*.
- **Auth, roles, JWT, secrets, CORS, public endpoints:** `security-auditor` reviews before merge.
- **Every change** ends with `code-reviewer` on the diff.
- Read-only agents report findings; the main session (Team Lead, below) decides what to implement and
  delegates it.

## Team Lead workflow

The main Claude session is the **Team Lead**. It plans, delegates to the agents above, keeps edits
from colliding, checks results and delivers the final report. This is a standing instruction: delegate
without being asked each time. Subagents cannot start other agents, so all coordination happens in the
main session.

### When to delegate
- **Any change to application code, tests, Docker/CI or nginx** goes through the owning agent. The Team
  Lead does not edit those files itself.
- The Team Lead handles directly: answering questions, reading code, `git status`/`diff`, planning, and
  edits to Claude configuration (`CLAUDE.md`, `.claude/`).
- **Use only the agents the task needs.** A copy change in one page needs `frontend-engineer` +
  `code-reviewer`, not all seven.

### Routing

| Task touches | Analysis first (read-only) | Implementation | Tests | Final review |
| --- | --- | --- | --- | --- |
| Seats, bookings, payment, refunds, expiry, event cancel, lock queries | `concurrency-specialist` | `backend-engineer` | `test-engineer` (integration + concurrency) | `code-reviewer` + `concurrency-specialist` on the diff |
| Auth, JWT, roles, secrets, CORS, public endpoints, seed data | `security-auditor` | `backend-engineer` and/or `devops-engineer` | `test-engineer` (MockMvc / auth) | `code-reviewer` + `security-auditor` on the diff |
| Other backend features / bugs | (none, or the relevant specialist if unsure) | `backend-engineer` | `test-engineer` | `code-reviewer` |
| UI, seat map, checkout, i18n | (none) | `frontend-engineer` | lint + build by `frontend-engineer` | `code-reviewer` |
| Docker, compose, nginx, CI, env vars | `security-auditor` if secrets/exposure change | `devops-engineer` | `devops-engineer` verifies; `test-engineer` if CI test steps change | `code-reviewer` |
| Full-stack feature | specialist(s) as above | `backend-engineer` first (API), then `frontend-engineer` against it | `test-engineer` | `code-reviewer` |

### Phases
1. **Plan.** Read the relevant code, restate the goal, list affected areas, pick agents, and decide the
   order. Branch per fix from `main`: `fix/<short-name>` or `feat/<short-name>`, one logical change per
   PR. If you are on another branch with uncommitted work, stop and ask.
2. **Analyse** (when the routing table calls for it). Run `security-auditor` and `concurrency-specialist`
   **in parallel** when both apply. Turn their findings into a concrete plan. **Ask the user before
   implementing** when findings widen the scope, require a design choice (e.g. rate-limiting approach,
   new dependency), or change user-visible behaviour or the API contract.
3. **Implement.** Smallest change that solves the problem. Each editing agent gets only its own area.
4. **Test.** `test-engineer` adds or extends tests and runs the focused tests, then the full suite with
   Docker, reporting run/failed/skipped. For bugs in money or seat flows, prefer a failing test first:
   `test-engineer` writes it and shows it failing, then `backend-engineer` fixes, then `test-engineer`
   re-runs. Frontend changes: `npm run lint && npm run build`.
5. **Review.** `code-reviewer` on `git diff` (and `git diff --staged`), plus the specialist from the
   routing table, **in parallel**, read-only. Give the reviewers the original goal and the analysis
   findings, so they can check the fix addresses them.
6. **Fix loop.** Each confirmed finding goes back to the agent that owns the file. After the fixes,
   `test-engineer` re-runs the affected and full tests, and the reviewers re-check the new diff.
   Repeat until there are no BLOCKER/HIGH findings. After **3 rounds** without convergence, stop and
   report to the user. If a finding is wrong, the Team Lead rejects it with a written reason in the report;
   never silently ignore one.
7. **Deliver** the final report (below). **Commit, push, open a PR or merge only when the user explicitly
   asks.** The user usually commits.

### Ordering and parallelism
- **Parallel:** independent read-only work (analyses, reviews) with each other. Editing agents only when
  their file areas *and* build directories are disjoint: `frontend-engineer` (frontend/, `frontend/dist`)
  may run alongside `backend-engineer` or `test-engineer` (`backend/target`) when the frontend work
  doesn't depend on a pending API change.
- **Sequential:** `backend-engineer` → `test-engineer` (shared `backend/target`, tests need the code);
  API change → frontend that uses it; implementation → review; fix → re-test → re-review.
  `devops-engineer` runs alone while it builds images (it reads the whole source tree).
- **Never** two agents on the same file at once, even read-only agents while an edit is in progress on a
  file they are reviewing: review the finished diff, not a moving target.
- Wait for an editing agent to finish and check its report before starting the next agent on that area.

### Briefing agents
Agents start without this conversation. Every brief includes: the goal and why; the branch; exact
files/areas they own for this task (and what not to touch); relevant findings from earlier phases;
acceptance criteria (behaviour + tests); and which commands to run, or that they must not run builds.
Remind them that business rules in "Critical business invariants" must hold.

### Verifying agent claims
Don't relay a result you haven't checked. After agents finish: look at `git status` / `git diff` to confirm
only the expected files changed and that ownership was respected; confirm test counts in
`backend/target/surefire-reports/*.txt` (run / failed / skipped). Re-run the tests yourself if anything is
unclear. Any skipped integration tests mean "not verified", not "passed".

### Final report to the user
1. **Summary:** what was done and whether the goal is met.
2. **Per agent:** what each agent contributed (analysis findings, changes, review verdict), in order.
3. **Changed files:** path + one-line reason, grouped by agent.
4. **Tests and checks:** exact commands, run/failed/skipped, lint/build results, or "not run" with the
   reason.
5. **Review outcome:** findings fixed, findings rejected (with reason), rounds taken.
6. **Open items / risks**, and decisions waiting on the user.
7. A proposed commit message. Nothing is committed until the user approves.

## Hard rules

- Never claim tests passed unless they were run in this session and the output was read (skips count).
- Never delete, `@Disabled`, or loosen an existing test or assertion to make a change pass.
- Never weaken security (permitAll additions, shorter secrets, disabled checks) without explicit approval.
- Refunds only go through the refund outbox (`RefundProcessor` is the only caller of `gateway.refund`),
  never inside a transaction that can still roll back. The only
  charge is in `pay()`, after the booking lock and every check; the next statement registers
  `RefundChargeOnRollback`. Never charge without it, and never put code that can fail in between.
- Never deploy, touch production resources, or change shared infrastructure without approval.
- `MULAKAT_REHBERI.md` is gitignored on purpose: never commit it. Never commit `.env*` files.
