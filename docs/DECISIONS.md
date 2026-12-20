# Decisions

This file records non-obvious choices. Each entry says what was decided and why.

## Phase 0: project skeleton

### Spring Boot 3.5.16

Spring Boot 4.x is now stable, but the project fixes the stack at the latest stable 3.x.
3.5.16 is the newest 3.x release. The parent POM inherits `spring-boot-starter-parent` so every
module uses the same dependency versions.

### One Maven module per app, empty modules for later phases

`receiver`, `client`, and `chaos` exist as modules from the start so the repository layout is
stable. They contain no code yet; later phases fill them in. Only `gateway` is a Spring Boot
application in Phase 0.

### Flyway is enabled with an empty V1 migration

An empty `V1__empty.sql` reserves the first migration slot and proves Flyway runs against Postgres
during the smoke test. Schema changes start at V2 in a later phase. Renumbering an already applied
migration would break Flyway checksums, so the empty V1 is intentional.

### Profiles select the payment provider

`application.yml` sets `ledgerpay.payment-provider=fake` for the default profile.
`application-stripe.yml` overrides it to `stripe` and reads `STRIPE_SECRET_KEY` from the
environment. Spring's default profile is literally named `default`, so no extra profile
activation is needed when no profile is set. No provider beans exist yet; later phases bind to
this property.

### Postgres defaults are local development values only

`application.yml` and `docker-compose.yml` default the database name, user, and password to
`ledgerpay`. These are local development credentials, not secrets. Real configuration comes from
environment variables, `.env` is gitignored, and `.env.example` contains placeholders.

### PostgreSQL 16 in both Compose and Testcontainers

Tests use Testcontainers with `postgres:16-alpine` rather than H2. H2 does not behave like
Postgres (locking, triggers, `FOR UPDATE`, constraint timing), so using a different database in
tests would hide the exact behaviour this project needs to demonstrate.

### Kafka healthcheck uses the broker API versions tool

The official `apache/kafka` image runs KRaft without ZooKeeper. The Compose healthcheck asks the
broker to list supported API versions, which only succeeds once the broker is accepting client
connections.

### Actuator exposes only health

Only the `health` web endpoint is exposed. It includes the database health indicator because the
JDBC starter is on the classpath, so `GET /actuator/health` is `UP` only when Postgres is
reachable and Flyway has run.

## Phase 1: ledger

### V1 stays empty; schema is V2 and V3

`V1__empty.sql` has already been applied in Phase 0. Editing an applied migration would change its
Flyway checksum, so the ledger schema is added as `V2__ledger_schema.sql` and the seeded chart of
accounts as `V3__seed_chart_of_accounts.sql`.

### Natural balances instead of one global signed balance

Entries store `direction` (`DEBIT`/`CREDIT`) and a positive `amount_minor`. A signed amount used for
balancing is `+amount_minor` for DEBIT and `-amount_minor` for CREDIT, so every transaction sums to
zero per currency.

`account_balances.balance_minor` stores the account's natural balance instead:

- assets increase with DEBIT,
- liabilities and revenue increase with CREDIT.

That makes wallet and revenue balances positive in normal operation, so `balance_minor >= 0` is a
meaningful CHECK constraint. The invariant SQL converts direction to the natural side using
`accounts.type`. There are only three account types today (`asset`, `liability`, `revenue`); any
future type with a different normal side must update the SQL in `LedgerService` and
`InvariantService` together.

### All account balances are nonnegative

The CHECK is global, not conditional on account type. Every account in the current chart is
naturally nonnegative (top-ups debit `stripe_clearing` and credit a wallet; payments debit a wallet
and credit `revenue`). A global CHECK is simpler than denormalizing an "is wallet" flag into
`account_balances`. Wallet accounts are still identified by the `wallet:` code prefix for the
"no negative wallet" invariant and future wallet endpoints.

### Balance updates happen in the service, not a trigger

`LedgerService.post` inserts entries, creates missing `account_balances` rows, locks them with
`SELECT ... FOR UPDATE` in `(account_id, currency)` order, checks overdraft, and updates balances
with `version = version + 1` in the same transaction. Doing this in Java keeps the SQL visible and
lets the service return a domain error for insufficient funds. The database still has the final
CHECK constraint if the service is bypassed.

### Both triggers are deferred

The balanced-per-currency check and the at-least-two-entries check are `DEFERRABLE INITIALLY
DEFERRED` constraint triggers. During a transaction, entries are inserted one at a time and the
intermediate state is intentionally unbalanced. Postgres checks at commit, after all entries
exist. A raw SQL test inside a transaction proves the database rejects an unbalanced transaction
even when Java validation is bypassed.

### Duplicate business keys return the existing transaction

`INSERT ... ON CONFLICT (business_key) DO NOTHING RETURNING id` is the first write. If no id is
returned, the service looks up the existing transaction id and returns it without inserting
entries or changing balances. This is deliberately independent of the HTTP idempotency layer that
arrives in a later phase: the business key is the last line of defence against double posting.

### Admin token is required at startup

`GET /admin/invariants` is protected by `X-Admin-Token`, compared with `MessageDigest.isEqual` to
avoid timing leaks. The value comes from `LEDGERPAY_ADMIN_TOKEN` through
`ledgerpay.admin-token`; there is no default in git. The application fails to start if the
property is missing. Tests set a test-only value through Spring test properties.

### Invariant checks return HTTP 200 with pass/fail flags

The admin endpoint is a diagnostic report, not a write. It returns HTTP 200 with an overall
`passed` boolean and one `passed` flag per check, so an operator or test can see which invariant
failed. Authentication failures still return 401 with the standard error envelope.

### Tests share one Postgres container but use unique account codes and business keys

Ledger tables reject DELETE, so tests cannot clean up rows between methods. Each test creates
unique account codes and business keys, and assertions compare balances on those isolated
accounts. This keeps tests independent without weakening the append-only rule.

### Lock-order test

`LedgerServiceTest.concurrentOppositePostsDoNotDeadlock` posts transfers in both directions
concurrently between two wallets. If the service locked balances in request order rather than
sorted order, the two transactions could deadlock. The test proves the chosen order works in
practice; Postgres would also abort one transaction on a real deadlock.

## Phase 3: API and payments

### Receipts are stateless signed tokens plus database state

A receipt is `v1.<base64url payload>.<base64url hmac>` where the payload is JSON with
`invoiceId`, `resourceId`, and `exp` (Unix seconds), signed with HMAC-SHA256 over the payload part.
The server does not store the token itself. Verification checks the signature with constant-time
comparison, checks expiry, and then checks the invoice row for payment and single-use state.
Binding `resourceId` into the signed payload prevents using a receipt for a different resource.

### Non-reusable receipts are consumed in the database

For a non-reusable resource, the first successful `GET` changes the invoice from `PAID` to
`CONSUMED` while holding a `FOR UPDATE` row lock. A second request with the same receipt gets a new
402 invoice instead of the resource. Concurrent requests cannot both consume the same receipt
because the invoice row is locked until commit. Reusable resources leave the invoice `PAID` until
the receipt expires.

### Idempotency keys are stored in Postgres with an in-progress lease

Every write endpoint requires `Idempotency-Key`. `idempotency_keys` is keyed by
`(endpoint, idempotency_key)` and stores a SHA-256 hash of the canonical body, a state
(`IN_PROGRESS` or `COMPLETED`), the stored response, and a 30-second `locked_until` lease.
Completed requests replay the stored response for the same body. A different body returns 422.
The same body while a request is still inside its lease returns 409. If a process crashes before
completing, the lease allows a later request to take over instead of wedging the key forever.
Claims are committed in their own short transaction (`REQUIRES_NEW`); the business transaction
and the `COMPLETED` update commit together. Failed business transactions release the claim so the
client can retry.

### Payment idempotency uses both the request key and the invoice business key

`POST /v1/payments` first checks the HTTP idempotency key. If that is bypassed with a different
key, the invoice row is locked and the ledger business key `payment:<invoice_id>` is still the
final guard: `LedgerService` returns the existing transaction instead of posting entries again.
Paying an already-paid invoice with the same wallet returns the existing receipt without charging
again; paying it with another wallet returns 409.

### Wallet reads compare cached and derived balances

`GET /v1/wallets/{id}` recomputes the balance from entries and reads `account_balances`. If they
differ, the endpoint returns 500 `balance_mismatch` instead of serving a wrong number. The
response includes both values so the check is visible to callers and tests.

### Insufficient funds is 409

The task allowed 402 or 409 for insufficient funds. A payment request that reaches `POST
/v1/payments` with an unfunded wallet is a conflict with the wallet's current state, so it returns
409 with code `insufficient_funds`. 402 is reserved for the resource endpoint's payment challenge.
The failed payment transaction leaves the invoice `OPEN`, charges nothing, and releases the
idempotency key.

### Local demo funding was a script until Phase 4

Phase 3 had no top-up API, so its quick demo used `scripts/demo-topup.sh` to insert a balanced top-up
ledger transaction directly with `psql`. Phase 4 adds the real `POST /v1/wallets/{id}/topups`
endpoint with `FakePaymentProvider`, so the script was removed and the README Quick demo uses the
endpoint instead.

## Phase 4: providers and top-ups

### Top-up states are PENDING, COMPLETED, FAILED

`V5__topups_schema.sql` stores each top-up with `wallet_id`, `amount_minor`, `currency`, `status`,
and a nullable unique `provider_charge_id`. The database CHECK requires every `COMPLETED` top-up
to have a `provider_charge_id`. `provider_charge_id` is unique so the same provider charge cannot
complete two different top-ups.

### PENDING is committed before the provider call

`TopupService.createTopup` claims the HTTP idempotency key, validates the wallet and currency,
and inserts the top-up row as `PENDING` before calling `PaymentProvider.charge`. That insert is
committed on its own, outside any long database transaction. Holding a database transaction open
across an external network call would hold locks and time out badly, and committing `PENDING`
first leaves a durable record if the process crashes during the call.

### Finalization is one atomic database transaction

When the provider reports success, one database transaction locks the top-up row, posts
`DEBIT stripe_clearing / CREDIT wallet` through `LedgerService` with business key
`topup:<provider_charge_id>`, marks the top-up `COMPLETED`, and stores the idempotency response.
If any of those steps fails, the whole transaction rolls back, leaving the top-up `PENDING` and no
ledger entry. The idempotency key stays `IN_PROGRESS` until its lease expires, which is correct for
an unknown outcome.

### The provider-succeeded-but-our-commit-failed window

There is an unavoidable window between Stripe (or the fake provider) committing a charge and our
database committing the finalization transaction. If the provider succeeds but our process crashes
or our database commit fails:

- the provider has a successful charge with our idempotency key and metadata `{wallet_id, topup_id}`,
- our database still has the top-up as `PENDING` (or `FAILED` if the provider call itself timed
  out after the provider succeeded) and has no ledger entry for it.

Phase 6 reconciliation closes this window. It calls `PaymentProvider.listCharges(from, to)`, which
for Stripe lists PaymentIntents in the time range and reads `topup_id` from metadata, then calls
`TopupService.recoverCharge(charge)`. That method locks the top-up row, checks the provider charge
matches the top-up amount and currency, posts the ledger transaction using the same business key
`topup:<provider_charge_id>`, and marks the top-up `COMPLETED` (including from `FAILED`). The unique
ledger business key and the row lock make repeated recovery safe: the credit happens at most once.
Phase 4 does not run the reconciliation loop yet, but it includes `recoverCharge` and tests the
recovery path with the fake provider's timeout-after-success failure.

### Fake provider is deterministic, durable, and injects failures for tests

`FakePaymentProvider` derives the charge id from the idempotency key, stores charges in the
`fake_provider_charges` PostgreSQL table (added in `V8__fake_provider_charges.sql`) by that key, and
returns the same charge on retries. It can inject `DECLINE`, `TIMEOUT_AFTER_SUCCESS` (record the
successful charge, then throw a timeout), and a delay before charging. `listCharges` filters stored
charges by creation time. Persisting fake charges means reconciliation still sees them after a
gateway restart or container kill, which is required for the chaos run and for recovery tests.
Integration tests call `reset()` before each test to clear the table.

### The idempotency key is passed to the provider as well

The request's `Idempotency-Key` is passed as the provider idempotency key and sent to Stripe via
`RequestOptions.setIdempotencyKey`. A retry after a crash or timeout reuses the same key, so the
provider returns the same charge instead of charging twice. Our own ledger business key
`topup:<provider_charge_id>` is still the final guard even if the idempotency layer is bypassed.

### Stripe provider looks up wallet_id from the top-up row

The required `PaymentProvider.charge(topupId, amountMinor, currency, idempotencyKey)` signature
does not take a wallet id, but Stripe metadata must include `wallet_id` and `topup_id`. Because
the top-up row is committed as `PENDING` before the provider call, `StripePaymentProvider` reads
`wallet_id` from `topups` by `topup_id`. The Stripe PaymentIntent is created with
`payment_method=pm_card_visa`, `confirm=true`, `automatic_payment_methods.enabled=true`, and
`allow_redirects=never`, all in test mode. The constructor rejects any secret key that does not
start with `sk_test_`, so a live key cannot accidentally be used.

### Top-up failure responses

Provider decline returns HTTP 402 with code `topup_declined`; provider timeout returns HTTP 504
with code `provider_timeout`; other provider errors return HTTP 502 with code `provider_error`.
In all three cases the top-up row is marked `FAILED` with no ledger entry, and the idempotency
claim is released so the client can retry later with the same key. A timeout after the provider
succeeded is still treated as a failed request now, with recovery left to reconciliation.

## Phase 5: events and webhooks

### Outbox events are written in the business transaction

`OutboxService.enqueue` uses `@Transactional(propagation = Propagation.MANDATORY)`, so calling it
without an active transaction fails instead of silently writing outside the business change. The
three event types are emitted as follows:

- `topup.completed` is inserted in the same transaction as `LedgerService.post("topup:<provider_charge_id>")`
  and the `topups.status = 'COMPLETED'` update, both in the normal success path and in
  `TopupService.recoverCharge`.
- `topup.failed` is inserted in the same transaction as the `PENDING` to `FAILED` update. Provider
  failure has no ledger entry, so there is no ledger change to pair it with. A top-up that timed out
  after the provider succeeded gets `topup.failed` first and may later get `topup.completed` when
  recovery applies the provider charge; both events describe a real state change.
- `payment.succeeded` is inserted in the same transaction as the payment ledger posting and the
  invoice `OPEN` to `PAID` update. Paying an already-paid invoice with a new idempotency key returns
  the existing receipt without posting again, so it does not emit another `payment.succeeded`.

### Event envelope, sequence, and aggregate id

`EventEnvelope` is serialized as JSON with `sequence` equal to the outbox row's `bigserial` id,
plus `event_id`, `type`, `aggregate_id`, `payload`, and `created_at`. The Kafka message key is
`aggregate_id`. All three event types use the wallet id as `aggregate_id` because they all change
wallet state; the payload carries the specific `topup_id` or `invoice_id`. This gives the receiver
one ordered stream per wallet and lets it compare `sequence` against the last sequence applied for
that aggregate.

### Publisher waits for the broker ack and can duplicate after a crash

`OutboxPublisher` selects unpublished rows `FOR UPDATE SKIP LOCKED`, sends each row with
`KafkaTemplate.send(...).get(30, SECONDS)`, and updates `published_at` only after the broker
acknowledges. The batch runs inside one database transaction so the row locks are held while
waiting for the broker. A failure rolls the batch back, leaving rows unpublished to be sent again.
The unavoidable at-least-once window is between the broker ack and the database commit: a crash
there rolls back `published_at`, so the same outbox row is published again on the next poll. The
Kafka key and envelope stay identical, and downstream consumers are idempotent by `event_id`.

### Webhook deliveries are created by an idempotent consumer

`WebhookDispatcher.onEvent` listens on `ledgerpay.events`. It inserts one `webhook_deliveries` row
per current endpoint with `UNIQUE (event_id, endpoint_id)` and `ON CONFLICT DO NOTHING`, storing the
exact Kafka message string in `event_json`. Consuming the same Kafka message twice (for example
after the publisher crash above) therefore does not create a second delivery or a second webhook
attempt. The consumer does not perform HTTP calls itself; a scheduled poller claims due `PENDING`
rows so a slow endpoint does not block the Kafka consumer.

### Signing, retries, and dead deliveries

`WebhookSigner` produces `Ledgerpay-Signature: t=<unix>,v1=<hex>` where the HMAC-SHA256 input is
`"{timestamp}.{body}"` and the body is the exact stored `event_json`. Each retry gets a fresh
timestamp in the header and signs the same body. The dispatcher runs each attempt in a transaction
that locks the delivery row with `FOR UPDATE SKIP LOCKED`, posts the body, records every attempt in
`webhook_delivery_attempts`, and updates the delivery. It retries non-2xx or network errors with
exponential backoff (`base * 2^(attempt-1)`, capped) plus random jitter up to
`ledgerpay.webhooks.max-attempts`; after the last failed attempt the delivery becomes `DEAD` and is
never retried. Holding the delivery row lock during the HTTP call is a deliberate simplicity
tradeoff for this single gateway; the lock prevents two dispatchers from recording the same
attempt.

### Webhook endpoint secrets are stored in the database

The gateway must keep each endpoint's secret to sign later deliveries, so `webhook_endpoints.secret`
is stored in PostgreSQL. `POST /v1/webhook-endpoints` returns the secret only in its creation
response; there is no endpoint that reads it back. Creation uses the normal `Idempotency-Key`
rules, so replaying the same key and body returns the stored creation response, including the
secret, without creating another endpoint. The receiver gets the secret through
`LEDGERPAY_WEBHOOK_SECRET`.

### Receiver processes each event in one transaction before returning 2xx

`ReceiverEventService.receive` verifies the signature and timestamp tolerance outside the database
transaction, then processes the event in one transaction:

- `processed_events` has `event_id` as its primary key; `INSERT ... ON CONFLICT DO NOTHING`
  detects duplicate delivery and returns `status: "duplicate"` without touching aggregate state.
- `aggregate_state` stores the last applied `sequence` per `aggregate_id`. The first event for an
  aggregate inserts the row. Later events lock the row `FOR UPDATE`; if the incoming `sequence` is
  less than or equal to the stored one, the event is recorded as processed for dedupe but returns
  `status: "stale"` and does not change state. Otherwise the state is updated.
- Because the controller returns the response only after the service transaction commits, a 2xx
  means the dedupe row and state update are durable. Invalid signature and timestamps outside the
  5-minute tolerance return 401 and write nothing.

The receiver uses its own Flyway history table (`receiver_flyway_schema_history`) with
`baseline-on-migrate: true` and `baseline-version: 0`. Flyway refuses to migrate a non-empty schema
that has no history table, and local development points both applications at the same `ledgerpay`
database; baseline version 0 lets Flyway create its history table next to the gateway tables and
still apply the receiver's `V1` migration.

## Phase 6: reconciliation

### What the report compares

`ReconciliationService.run(from, to, repair)` works with an ISO-8601 window and compares three
views of a top-up by `provider_charge_id`:

- Provider charges returned by `PaymentProvider.listCharges(from, to)`. Only succeeded charges
  are considered.
- Completed top-ups (`topups.status = 'COMPLETED'`) whose `updated_at` is inside the window.
- Ledger transactions with `kind = 'TOPUP'`, `business_key = 'topup:<provider_charge_id>'`, and
  `created_at` inside the window.

The union of those charge ids is classified once each. For every provider charge in the union the
service also looks up its top-up by `topupId` and its ledger transaction by the exact business key,
so a pending or failed top-up left behind by a crash is still matched to the provider charge. The
report is returned as JSON and stored in `reconciliation_reports` with the full report JSONB and a
`reconciliation_reports.id` matching `report_id`.

### Categories with examples

All examples assume the chart of accounts: top-ups post DEBIT `stripe_clearing` and CREDIT
`wallet:<id>` for the same amount.

- `MATCHED`: the provider lists charge `ch_fake_123` for 500 USD, `topups` has a `COMPLETED` row
  with `provider_charge_id = 'ch_fake_123'` and `amount_minor = 500`, and the ledger has a
  `topup:ch_fake_123` transaction with `DEBIT stripe_clearing 500 USD` and
  `CREDIT wallet:<id> 500 USD`. Nothing to do.
- `MISSING_IN_LEDGER`: the provider lists charge `ch_fake_123` for 500 USD, but there is no
  ledger transaction for `topup:ch_fake_123` (typically because the provider succeeded and then
  our process crashed or timed out before the final database transaction). The top-up may still be
  `PENDING`, or may have been marked `FAILED` after a timeout even though the provider charge
  succeeded. This is the only category repaired when `repair=true`.
- `MISSING_AT_PROVIDER`: our database has a `COMPLETED` top-up and a ledger transaction for
  `topup:ch_fake_123`, but `listCharges(from, to)` does not return `ch_fake_123` (for example the
  provider charge was deleted, or the provider data no longer contains it). We report it and do
  not delete or reverse anything.
- `AMOUNT_MISMATCH`: the provider lists `ch_fake_123` for 500 USD, but the related top-up row or
  ledger entries say 600 USD, or use a different currency. We report both amounts in the item
  message and never edit the ledger amount or provider charge.
- `DUPLICATE_IN_LEDGER`: the ledger transaction `topup:ch_fake_123` has more than two entries, for
  example a second balanced DEBIT `stripe_clearing` / CREDIT `wallet:<id>` pair was appended to the
  same transaction. The unique business key prevents posting a second transaction with the same
  key, so reconciliation detects duplicate entries inside the existing transaction. We report it
  and change nothing.

### Repair is idempotent and only touches MISSING_IN_LEDGER

When `repair=true`, each `MISSING_IN_LEDGER` item calls `TopupService.recoverCharge` with the
provider charge from the report. `recoverCharge` locks the top-up row, posts the ledger
transaction with the same unique business key `topup:<provider_charge_id>`, updates the top-up to
`COMPLETED` with the provider charge id, and enqueues `topup.completed` in one database
transaction. `LedgerService.post` uses `business_key` uniqueness plus `ON CONFLICT DO NOTHING`,
and `recoverCharge` is a no-op when the top-up is already completed with the same charge (it still
calls `creditWallet`, which is safe because the ledger business key is unique). A second repair
run therefore finds the item as `MATCHED` and changes nothing. If recovery fails (for example a
provider charge with no top-up row), the item stays `MISSING_IN_LEDGER`, `repaired` is `false`, and
`repair_error` explains why; the rest of the report is still produced and stored. No other
category is ever modified by repair.

### Scheduled reconciliation

`ReconciliationScheduler` is disabled by default (`ledgerpay.reconciliation.scheduled-enabled:
false`). When enabled it runs every `ledgerpay.reconciliation.interval-ms` (default 60000) over
`[now - lookback, now]` where `lookback` defaults to `PT1H`. Repair is off unless
`ledgerpay.reconciliation.repair-on-schedule` is true. Scheduled runs call the same
`ReconciliationService.run`, so they also store a report row on every run.


## Phase 7: proof tests and chaos

### Property-based coverage uses jqwik with Spring

`jqwik` does not inject Spring beans into property test classes on its own, so the Phase 7 property
test uses `@JqwikSpringSupport` from `jqwik-spring`. `ProofPropertyTest` generates random sequences
of wallet creation, top-ups, payments, duplicate requests, and retries, then checks the per-key
response consistency, at-most-one-effect rules, idempotency-key cleanup, and invariants after each
sequence.

### Proof tests get a fresh database

`AdminInvariantsTest` and the Phase 7 proof tests extend `ProofIntegrationTest`, which starts its
own PostgreSQL container instead of sharing the general test database. Global checks such as
`money_conserved` compare all wallets and completed top-ups; other tests deliberately insert raw
ledger rows (for example to test database triggers), which would otherwise pollute that global
check. `ProofConcurrencyTest` runs 200 threads over shared wallets with random payments, top-ups,
and duplicate keys, then checks the same invariants.

### `money_conserved`

`InvariantService` now reports five checks, including `money_conserved`: for each currency, the sum
of wallet balances plus revenue equals the sum of completed top-ups. This catches lost or invented
money even when per-transaction balance checks pass. It is exposed by `/admin/invariants` and is
also checked by the chaos `InvariantChecker`.

### Chaos runs in an isolated Compose project

`chaos/run.sh` uses Compose project `ledgerpay-chaos` with ports `15432` (Postgres), `19092`
(Kafka), and `18080` (gateway), and removes the project and its volume on exit, so it does not
collide with a normal local stack on `5432/9092/8080`. The gateway runs with the fake provider and
a short idempotency lease so in-progress claims from killed processes can be retried within the
run.

The fault deck is shuffled blocks of `gateway, gateway, kafka, postgres`. Load only needs Postgres
and the gateway, so after killing Kafka the script starts the container and continues scheduling
faults without blocking on Kafka's health; the post-load restore waits for Kafka to be healthy
before running reconciliation. `LoadGenerator` paces payments and schedules duplicate/retry
requests so retries overlap kills. See `docs/CHAOS.md`.

### `V8` persists fake provider charges

Phase 7 added `V8__fake_provider_charges.sql`. Without it, a gateway container kill would erase
in-memory fake charges while top-ups/ledger rows persisted, causing reconciliation to report false
`MISSING_AT_PROVIDER` items. The fake provider is still the default and still needs no network.

## Phase 8: expand/contract migration

### Target choice: `idempotency_keys.currency`

We chose adding a mandatory `currency` column to `idempotency_keys` over renaming
`ledger_entries.amount_minor` to `amount_cents_v2`. The ledger is append-only: `V2` installs
triggers that reject `UPDATE` on `ledger_entries`, and a batched backfill for a rename would need
to update every existing row. Allowing updates during a migration would violate hard rule 3. The
idempotency table has no append-only requirement, and the new column is a useful scope attribute
for the existing idempotency handling.

### Currency scope and the `XXX` sentinel

The column records the currency of the operation that created the key (wallet/top-up currency,
invoice currency for payments). The primary key remains `(endpoint, idempotency_key)`: currency is
not a new key partition, because reusing the same key with a different body/currency must still be
a `422 idempotency_key_conflict`, not a new side effect. `POST /v1/webhook-endpoints` has no
currency, and some legacy rows cannot be derived, so those use the ISO 4217 `XXX` ("no currency")
sentinel. On the read path, `NULL` and `XXX` are treated as unknown and do not block replay.

### Rolling-deploy compatibility is explicit in code

`IdempotencyService` checks `information_schema` once for the presence of the `currency` column.
If it is missing (the pre-expand schema), writes omit it and reads use the old query. If it exists,
writes include it, and reads include it only when
`ledgerpay.idempotency.currency-read-enabled` is true. This makes old/new schema combinations safe
during a rolling deploy and avoids requiring a coordinated restart. Column detection is cached in
a volatile field after the first check.

### Backfill is a Java job, committed per batch

`IdempotencyCurrencyBackfill` derives currencies from the stored response JSON (`currency`, or the
invoice lookup for `invoice_id` in payment responses) and assigns `XXX` when no currency can be
derived. It selects `WHERE currency IS NULL` ordered by the primary key and commits each batch in
its own transaction through `TransactionTemplate`. Re-running after a crash continues with the
remaining `NULL` rows; re-running after completion updates nothing. Each update has
`AND currency IS NULL`, so concurrent runs or retries cannot overwrite an already-backfilled value.
The opt-in `IdempotencyCurrencyBackfillRunner` logs the result and fails startup if any `NULL` rows
remain. Verification is `SELECT count(*) FROM idempotency_keys WHERE currency IS NULL`, which must return
zero.

### Contract refuses to run on incomplete data

`V10__idempotency_currency_contract.sql` checks for `NULL` currencies before `SET NOT NULL` and
raises an explicit exception mentioning the backfill job. Flyway wraps the migration in a
transaction, so a failed contract leaves the schema at `V9`. The compatibility test also verifies
that the migration fails before backfill and succeeds after.

### Compatibility tests run app code against schemas N-1 and N+1

`IdempotencyCurrencyMigrationTest` uses a dedicated PostgreSQL Testcontainer, resets the schema
between cases, migrates with Flyway to target `V8`, `V9`, or `V10`, and constructs the application
services directly. It covers the expand write path against `V8` and `V10`, the read switch against
`V9` and `V10` (including flag off and null legacy rows), the backfill across a simulated restart,
and the contract refusal/success transition. See `docs/MIGRATION.md` for deploy and rollback steps.
