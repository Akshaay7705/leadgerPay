# LedgerPay

LedgerPay is a portfolio project showing how to move money correctly under retries, crashes,
concurrency, and schema changes. A client requests a paid resource, receives `402 Payment
Required`, pays an invoice from a prepaid wallet with an `Idempotency-Key`, and receives a signed
receipt. Every money movement is recorded in an append-only double-entry ledger in PostgreSQL.

## What it is and is not

**It is:**

- A small Spring Boot 3 / Java 21 HTTP API with PostgreSQL 16, Flyway, plain JDBC (`JdbcClient`),
  Kafka, and a Stripe test-mode provider behind a `PaymentProvider` interface.
- A worked example of: database-enforced double-entry invariants, persistent idempotency keys,
  transactional outbox to Kafka, HMAC-signed and deduplicated webhooks, provider reconciliation
  with idempotent repair, property/concurrency proof tests, fault-injection (chaos) scripts, and
  an expand/contract Flyway migration with rolling-deploy compatibility tests.

**It is not:**

- An MPP (machine payments protocol) implementation. There is no protocol negotiation, payment
  channel, streaming micropayment, or on-chain settlement here. It is an HTTP 402 flow with a
  prepaid wallet and signed receipts.
- Production-ready or a real payment processor. It uses the Stripe test mode or a deterministic
  fake provider, stores no card data, and has no real customer onboarding.
- A full wallet product: no withdrawals, refunds, chargebacks, currency conversion, or wallet
  deletion.
- A high-availability or multi-region system. Local Compose runs single-node PostgreSQL and
  single-node Kafka.
- A complete client SDK/CLI yet: the `client` Maven module is an empty scaffold. The demo below
  uses `curl`.

## Architecture

```mermaid
flowchart LR
    Client[Client / curl / AI agent] -->|HTTP + Idempotency-Key| GW[Gateway]
    GW --> PG[(PostgreSQL 16<br/>wallets, invoices, idempotency_keys,<br/>ledger, balances, topups, outbox, webhooks)]
    GW -->|PaymentProvider| PP{PaymentProvider}
    PP --> Fake[FakePaymentProvider<br/>default, stored in Postgres]
    PP --> Stripe[StripePaymentProvider<br/>test mode only]
    GW -->|same DB transaction| OB[outbox_events]
    OB --> Pub[OutboxPublisher]
    Pub -->|topic ledgerpay.events<br/>key = aggregate_id| Kafka[(Kafka)]
    Kafka --> Disp[WebhookDispatcher<br/>idempotent consumer + retry poller]
    Disp -->|signed HMAC POST| Receiver[receiver /hooks]
    Receiver --> RecDB[(PostgreSQL<br/>processed_events, aggregate_state)]
    Admin[Admin token] -->|/admin/invariants<br/>/admin/reconciliation/run| GW
```

Key ideas:

- **Idempotency is in PostgreSQL**, not memory. The same key and body replays the stored response;
  a different body returns `422`; an unfinished key returns `409` until its lease expires.
- **Double-entry ledger is enforced in the database**: deferred constraint triggers require at
  least two entries per transaction and a zero signed sum per currency; triggers reject
  `UPDATE`, `DELETE`, and `TRUNCATE` on ledger tables; business keys are unique; account balances
  are cached in the same transaction and checked against entries.
- **Outbox at-least-once + idempotent consumers**: events are written in the business transaction;
  a publisher crash after a Kafka ack can duplicate a message, but webhook deliveries are unique
  on `(event_id, endpoint_id)` and the receiver dedupes by `event_id`.
- **Webhooks** use `Ledgerpay-Signature: t=<unix>,v1=<hex>` with HMAC-SHA256 over
  `"{timestamp}.{body}"`, constant-time comparison, a 5-minute timestamp tolerance, random
  retries with backoff, and a `DEAD` state after `max-attempts`.

## Requirements

- Java 21 (if `java -version` is not 21, set `JAVA_HOME` to a JDK 21)
- Docker with Docker Compose, for local infrastructure and Testcontainers
- `curl`, `sed`, and `date` for the demo commands

## Run the gateway

Start PostgreSQL 16 and Kafka (KRaft, single node):

```bash
docker compose up -d
```

Set the required secrets and start the gateway with the default fake provider:

```bash
export LEDGERPAY_ADMIN_TOKEN=dev-admin-token
export LEDGERPAY_RECEIPT_SECRET=dev-receipt-secret
./mvnw -pl gateway spring-boot:run
```

`LEDGERPAY_ADMIN_TOKEN` protects admin endpoints. `LEDGERPAY_RECEIPT_SECRET` signs payment
receipts. Neither has a secret default in git. Database defaults match `docker-compose.yml`
(`ledgerpay`/`ledgerpay` on `localhost:5432`); Kafka defaults to `localhost:9092`. Copy
`.env.example` to `.env` (gitignored) if you prefer environment files. See
`docs/DECISIONS.md` for configuration and design choices.

To run against Stripe test mode instead of the fake provider:

```bash
export SPRING_PROFILES_ACTIVE=stripe
export STRIPE_SECRET_KEY=sk_test_replace_with_your_test_key
export LEDGERPAY_ADMIN_TOKEN=dev-admin-token
export LEDGERPAY_RECEIPT_SECRET=dev-receipt-secret
./mvnw -pl gateway spring-boot:run
```

The Stripe provider refuses to start unless the key starts with `sk_test_`. It creates a
test-mode PaymentIntent with `pm_card_visa`, `confirm=true`,
`automatic_payment_methods.enabled=true` with redirects disallowed, metadata `wallet_id` and
`topup_id`, and the request's `Idempotency-Key` passed to Stripe via `RequestOptions`.

## Quick demo

Run these in a second terminal while the gateway is running. They create a wallet, top it up
through the fake provider, complete the 402 flow, prove the receipt is single-use, and check the
ledger invariants.

```bash
BASE=http://localhost:8080

# 1. Create a wallet. Every write endpoint requires an Idempotency-Key.
WALLET_JSON=$(curl -s -X POST "$BASE/v1/wallets" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: demo-wallet-$(date +%s)" \
  -d '{"currency":"USD"}')
echo "$WALLET_JSON"
WALLET_ID=$(printf '%s' "$WALLET_JSON" | sed -E 's/.*"wallet_id":"([^"]+)".*/\1/')

# 2. Top up the wallet. The default fake provider completes immediately.
TOPUP_JSON=$(curl -s -X POST "$BASE/v1/wallets/$WALLET_ID/topups" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: demo-topup-$(date +%s)" \
  -d '{"amount_minor":500,"currency":"USD"}')
echo "$TOPUP_JSON"

# 3. Request a paid resource without a receipt: 402 with a payment challenge.
curl -s -D /tmp/ledgerpay-402.headers -o /tmp/ledgerpay-402.json "$BASE/v1/resources/report"
cat /tmp/ledgerpay-402.headers
cat /tmp/ledgerpay-402.json
INVOICE_ID=$(sed -E 's/.*"invoice_id":"([^"]+)".*/\1/' /tmp/ledgerpay-402.json)

# 4. Pay the invoice from the wallet. This posts DEBIT wallet / CREDIT revenue once.
PAY_JSON=$(curl -s -X POST "$BASE/v1/payments" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: demo-payment-$(date +%s)" \
  -d "{\"invoice_id\":\"$INVOICE_ID\",\"wallet_id\":\"$WALLET_ID\"}")
echo "$PAY_JSON"
RECEIPT=$(printf '%s' "$PAY_JSON" | sed -E 's/.*"receipt":"([^"]+)".*/\1/')

# 5. Repeat the resource GET with the receipt: 200.
curl -s -H "Authorization: Payment $RECEIPT" "$BASE/v1/resources/report"

echo

# 6. Use the same receipt again: 402, because "report" is single-use.
curl -s -w ' [HTTP %{http_code}]\n' \
  -H "Authorization: Payment $RECEIPT" "$BASE/v1/resources/report"

# 7. Wallet balance is 300 minor units; cached and derived values match.
curl -s "$BASE/v1/wallets/$WALLET_ID"

echo

# 8. Ledger invariants still pass (all five checks).
curl -s -H "X-Admin-Token: dev-admin-token" "$BASE/admin/invariants"

echo
```

Expected key results:

- Step 1 returns `201` with `wallet_id` and `currency` `USD`.
- Step 2 returns `status` `COMPLETED`, a `topup_id`, and a `provider_charge_id`.
- Step 3 returns HTTP `402` with `WWW-Authenticate: Payment realm=ledgerpay` and JSON containing
  `invoice_id`, `amount_minor` (`200`), `currency` (`USD`), `pay_url`, and `expires_at`.
- Step 4 returns a signed `receipt`.
- Step 5 returns `{"id":"report",...}` with HTTP `200`.
- Step 6 returns HTTP `402`; the receipt is consumed after first use.
- Step 7 returns `balance_minor` and `derived_balance_minor` both equal to `300`.
- Step 8 returns `"passed":true` with all five checks passing.

Useful demo variations:

- Replay step 4 with the **same** `Idempotency-Key` and body: you get the stored response back
  without a second ledger posting. Change the body with the same key: `422
  idempotency_key_conflict`. Send a key that is still in progress: `409
  idempotency_in_progress`.
- Try a payment larger than the wallet balance: `409 insufficient_funds`, with no ledger entry and
  the idempotency key released for retry.

## Failure scenarios and tests

Each row links to the test or script that proves the stated behaviour.

| Scenario | What happens | Proven by |
|---|---|---|
| Client repeats a request with the same `Idempotency-Key` and body | Stored response is replayed; no second wallet/top-up/payment effect | [`PaymentFlowTest`](gateway/src/test/java/dev/ledgerpay/api/PaymentFlowTest.java), [`TopupFlowTest`](gateway/src/test/java/dev/ledgerpay/api/TopupFlowTest.java), [`WebhookEndpointTest`](gateway/src/test/java/dev/ledgerpay/api/WebhookEndpointTest.java) |
| Same key with a different body or currency | `422 idempotency_key_conflict` | [`PaymentFlowTest`](gateway/src/test/java/dev/ledgerpay/api/PaymentFlowTest.java), [`IdempotencyCurrencyMigrationTest`](gateway/src/test/java/dev/ledgerpay/idempotency/IdempotencyCurrencyMigrationTest.java) |
| Same key while the original request is still running | `409 idempotency_in_progress`; lease expiry lets a retry take over | [`PaymentFlowTest#inProgressIdempotencyKeyReturnsConflict`](gateway/src/test/java/dev/ledgerpay/api/PaymentFlowTest.java) |
| Missing `Idempotency-Key` on any write endpoint | `400 idempotency_key_required`; no side effect | [`PaymentFlowTest#missingIdempotencyKeyIsRejected`](gateway/src/test/java/dev/ledgerpay/api/PaymentFlowTest.java) |
| Process crashes after provider success but before the final database commit | Top-up stays `PENDING`/`FAILED` with no ledger entry at the time; reconciliation reports `MISSING_IN_LEDGER` and `repair=true` posts the single `topup:<provider_charge_id>` transaction | [`TopupFlowTest#timeoutAfterSuccessIsRecoverableAndNeverDoubled`](gateway/src/test/java/dev/ledgerpay/api/TopupFlowTest.java), [`ReconciliationTest#crashBeforeLedgerCommitIsDetectedAndRepairedIdempotently`](gateway/src/test/java/dev/ledgerpay/api/ReconciliationTest.java) |
| Provider declines a top-up | Top-up becomes `FAILED`, no ledger entry, `topup.failed` outbox event | [`TopupFlowTest#declinedTopupMarksFailedAndDoesNotCredit`](gateway/src/test/java/dev/ledgerpay/api/TopupFlowTest.java), [`EventsTest#declinedAndTimedOutTopupsEnqueueFailedEventsAndRecoveryEnqueuesCompleted`](gateway/src/test/java/dev/ledgerpay/api/EventsTest.java) |
| Provider charge is missing from our database/ledger | Reported as `MISSING_AT_PROVIDER` and never deleted or changed | [`ReconciliationTest#completedTopupMissingAtProviderIsReportedAndNotChanged`](gateway/src/test/java/dev/ledgerpay/api/ReconciliationTest.java) |
| Provider amount/currency differs from ours | Reported as `AMOUNT_MISMATCH`; no ledger edit | [`ReconciliationTest#amountMismatchIsReportedButNotChanged`](gateway/src/test/java/dev/ledgerpay/api/ReconciliationTest.java) |
| Ledger transaction has duplicate/unexpected entries | Reported as `DUPLICATE_IN_LEDGER`; no repair | [`ReconciliationTest#duplicateLedgerEntriesAreReportedAndNotChanged`](gateway/src/test/java/dev/ledgerpay/api/ReconciliationTest.java) |
| Repair is run twice | Second run is idempotent and changes nothing | [`ReconciliationTest#crashBeforeLedgerCommitIsDetectedAndRepairedIdempotently`](gateway/src/test/java/dev/ledgerpay/api/ReconciliationTest.java) |
| Crash between Kafka send and outbox `published_at` update | Publisher re-sends the same event; receiver/consumer dedupes, so no second delivery or effect | [`OutboxPublisherTest#crashBetweenKafkaSendAndPublishMarkCausesDuplicateMessageButNoDuplicateDelivery`](gateway/src/test/java/dev/ledgerpay/outbox/OutboxPublisherTest.java), [`ReceiverWebhookTest#validEventIsProcessedAndDuplicateDeliveryIsProcessedOnce`](receiver/src/test/java/dev/ledgerpay/receiver/ReceiverWebhookTest.java) |
| Webhook endpoint is down or returns 5xx | Delivery retries with exponential backoff plus jitter, then becomes `DEAD` after `max-attempts`; listed by `GET /v1/webhook-deliveries?status=DEAD` | [`WebhookDeliveryTest#failedDeliveryRetriesThenBecomesDeadAndIsListed`](gateway/src/test/java/dev/ledgerpay/webhooks/WebhookDeliveryTest.java), [`WebhookDispatcherBackoffTest#backoffGrowsExponentiallyWithJitterAndIsCapped`](gateway/src/test/java/dev/ledgerpay/webhooks/WebhookDispatcherBackoffTest.java) |
| Webhook body is tampered with or signature is wrong/old | Receiver rejects with `401` and writes nothing; timestamps older than 5 minutes are rejected | [`ReceiverWebhookTest#tamperedBodyAndWrongSignatureAreRejected`](receiver/src/test/java/dev/ledgerpay/receiver/ReceiverWebhookTest.java), [`ReceiverWebhookTest#oldTimestampIsRejected`](receiver/src/test/java/dev/ledgerpay/receiver/ReceiverWebhookTest.java) |
| Webhook events arrive out of order for one wallet | Receiver records the duplicate/stale event but does not regress aggregate state | [`ReceiverWebhookTest#outOfOrderEventDoesNotRegressState`](receiver/src/test/java/dev/ledgerpay/receiver/ReceiverWebhookTest.java) |
| Wallet would go negative | Database `CHECK` and row locks reject the payment with `409 insufficient_funds` | [`LedgerServiceTest#overdraftIsRejected`](gateway/src/test/java/dev/ledgerpay/ledger/LedgerServiceTest.java) |
| Two opposite transfers run concurrently | Accounts are locked in id order by `(account_id, currency)`; no deadlock | [`LedgerServiceTest#concurrentOppositePostsDoNotDeadlock`](gateway/src/test/java/dev/ledgerpay/ledger/LedgerServiceTest.java) |
| Random sequences of retries/payments/top-ups | Invariants, response consistency, and at-most-one effect per key hold; 200-thread concurrent proof also passes | [`ProofPropertyTest`](gateway/src/test/java/dev/ledgerpay/proof/ProofPropertyTest.java), [`ProofConcurrencyTest`](gateway/src/test/java/dev/ledgerpay/proof/ProofConcurrencyTest.java) |
| Gateway, Kafka, or PostgreSQL container is killed during load | Load retries with duplicate keys, then `/admin/invariants` and reconciliation must be clean | [`chaos/run.sh`](chaos/run.sh), [`docs/CHAOS.md`](docs/CHAOS.md) |
| Rolling deploy across the idempotency currency migration | Old/new app code works against schemas `V8`, `V9`, and `V10`; contract refuses incomplete backfill | [`IdempotencyCurrencyMigrationTest`](gateway/src/test/java/dev/ledgerpay/idempotency/IdempotencyCurrencyMigrationTest.java), [`docs/MIGRATION.md`](docs/MIGRATION.md) |

## Invariants

The full enforcement-and-test table is in [`docs/INVARIANTS.md`](docs/INVARIANTS.md). Summary:

| Invariant | Enforced by | Tests |
|---|---|---|
| Every ledger transaction has at least two entries | Deferred constraint trigger `ledger_transactions_min_entries` in `V2__ledger_schema.sql` | [`LedgerServiceTest`](gateway/src/test/java/dev/ledgerpay/ledger/LedgerServiceTest.java) |
| Entries balance per currency | Deferred constraint trigger `ledger_entries_balanced` in `V2` | [`LedgerServiceTest#unbalancedPostIsRejectedByDatabase`](gateway/src/test/java/dev/ledgerpay/ledger/LedgerServiceTest.java) |
| Ledger is append-only (no UPDATE/DELETE/TRUNCATE) | Triggers in `V2` reject mutations even from raw SQL | [`LedgerServiceTest#ledgerTablesRejectUpdateDeleteAndTruncate`](gateway/src/test/java/dev/ledgerpay/ledger/LedgerServiceTest.java) |
| Business key posts at most once | Unique `ledger_transactions.business_key` + `ON CONFLICT DO NOTHING` | [`LedgerServiceTest#duplicateBusinessKeyDoesNotDoublePost`](gateway/src/test/java/dev/ledgerpay/ledger/LedgerServiceTest.java), [`PaymentFlowTest#payingSameInvoiceTwiceDoesNotChargeTwice`](gateway/src/test/java/dev/ledgerpay/api/PaymentFlowTest.java) |
| Wallet balances never negative | `account_balances` `CHECK (balance_minor >= 0)` plus row locks | [`LedgerServiceTest#overdraftIsRejected`](gateway/src/test/java/dev/ledgerpay/ledger/LedgerServiceTest.java), [`ProofConcurrencyTest`](gateway/src/test/java/dev/ledgerpay/proof/ProofConcurrencyTest.java) |
| Cached balances equal sum of entries | Updated in the same transaction as entries; `InvariantService` check | [`LedgerServiceTest`](gateway/src/test/java/dev/ledgerpay/ledger/LedgerServiceTest.java), [`AdminInvariantsTest`](gateway/src/test/java/dev/ledgerpay/api/AdminInvariantsTest.java) |
| Total money is conserved | `InvariantService.moneyConserved`; same-transaction top-ups/ledger changes | [`AdminInvariantsTest`](gateway/src/test/java/dev/ledgerpay/api/AdminInvariantsTest.java), [`ProofPropertyTest`](gateway/src/test/java/dev/ledgerpay/proof/ProofPropertyTest.java), [`ProofConcurrencyTest`](gateway/src/test/java/dev/ledgerpay/proof/ProofConcurrencyTest.java) |
| Idempotency: replay, conflict, in-progress, required key | PostgreSQL `idempotency_keys` with request hash, lease, and currency check | [`PaymentFlowTest`](gateway/src/test/java/dev/ledgerpay/api/PaymentFlowTest.java), [`TopupFlowTest`](gateway/src/test/java/dev/ledgerpay/api/TopupFlowTest.java), [`IdempotencyCurrencyMigrationTest`](gateway/src/test/java/dev/ledgerpay/idempotency/IdempotencyCurrencyMigrationTest.java) |
| Outbox event commits atomically with state change | `OutboxService.enqueue` is `Propagation.MANDATORY` inside the business transaction | [`EventsTest`](gateway/src/test/java/dev/ledgerpay/api/EventsTest.java) |
| Webhook signatures and dedupe | HMAC-SHA256 over `timestamp.body`, constant-time compare, 5-minute tolerance, unique event ids | [`ReceiverWebhookTest`](receiver/src/test/java/dev/ledgerpay/receiver/ReceiverWebhookTest.java), [`WebhookDeliveryTest`](gateway/src/test/java/dev/ledgerpay/webhooks/WebhookDeliveryTest.java) |
| Provider reconciliation detects drift and repairs only `MISSING_IN_LEDGER` idempotently | `ReconciliationService` + `TopupService.recoverCharge`; unique business key | [`ReconciliationTest`](gateway/src/test/java/dev/ledgerpay/api/ReconciliationTest.java) |
| Schema changes are safe during rolling deploys | Expand/contract migrations `V9`, `V10`; column detection and read flag | [`IdempotencyCurrencyMigrationTest`](gateway/src/test/java/dev/ledgerpay/idempotency/IdempotencyCurrencyMigrationTest.java) |

## Tests

Run the full build (gateway tests, receiver tests, and all modules):

```bash
./mvnw verify
```

This runs JUnit 5, AssertJ, jqwik property tests, and Testcontainers-backed PostgreSQL 16 and
Kafka tests. Docker must be running. The GitHub Actions workflow in `.github/workflows/verify.yml`
runs `./mvnw -B verify` after checking `docker compose config`.

Run one test class:

```bash
./mvnw -pl gateway -Dtest=IdempotencyCurrencyMigrationTest test
./mvnw -pl gateway -Dtest=ProofPropertyTest,ProofConcurrencyTest test
./mvnw -pl receiver test
```

The gateway tests cover ledger invariants including raw SQL attempts to break them, idempotency
replay/conflict/in-progress, the full 402 payment flow (single-use and reusable receipts, tampering,
insufficient funds, expiry, unknown wallets), top-up success/decline/timeout recovery, outbox
events and Kafka publishing, duplicate delivery after publisher crash, signed webhook delivery and
retries to `DEAD`, receiver signature/dedupe/order handling, reconciliation categories and repair,
provider validation (fake and Stripe test mode), and the expand/contract migration compatibility
matrix. Unit tests cover Stripe test-key validation, webhook backoff, the fake provider, and the
reconciliation scheduler flag.

## Chaos and proof runs

Run the fault-injection script:

```bash
./chaos/run.sh
```

It starts an isolated Compose project on ports `15432/19092/18080`, generates duplicate payment
traffic, randomly `SIGKILL`s the gateway, Kafka, and PostgreSQL containers, restarts them, then
checks `/admin/invariants` and reconciliation. Reports and raw artifacts are written under
`chaos/reports/` (gitignored); the script exits non-zero on failure. Details and overrides are in
[`docs/CHAOS.md`](docs/CHAOS.md). This repository does not hardcode chaos numbers in the README;
only the script produces them.

See [`docs/INVARIANTS.md`](docs/INVARIANTS.md) for the property and concurrency proof tests.

## Event -> Kafka -> receiver demo

This shows a top-up event flowing from the gateway's outbox through Kafka to the receiver. Start
the gateway first as above.

In a second terminal, register a webhook endpoint pointing at the receiver and keep the returned
secret:

```bash
BASE=http://localhost:8080
HOOK_JSON=$(curl -s -X POST "$BASE/v1/webhook-endpoints" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: demo-hook-$(date +%s)" \
  -d '{"url":"http://localhost:8081/hooks"}')
echo "$HOOK_JSON"
```

The secret is returned only in this creation response (replaying the same `Idempotency-Key` and body
returns the stored response). Start the receiver in a third terminal, replacing the placeholder
with the `secret` value printed above:

```bash
export LEDGERPAY_WEBHOOK_SECRET='whsec_replace_with_the_secret_printed_above'
./mvnw -pl receiver spring-boot:run
```

Now create a wallet and top it up in the second terminal:

```bash
WALLET_JSON=$(curl -s -X POST "$BASE/v1/wallets" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: demo-event-wallet-$(date +%s)" \
  -d '{"currency":"USD"}')
WALLET_ID=$(printf '%s' "$WALLET_JSON" | sed -E 's/.*"wallet_id":"([^"]+)".*/\1/')

curl -s -X POST "$BASE/v1/wallets/$WALLET_ID/topups" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: demo-event-topup-$(date +%s)" \
  -d '{"amount_minor":500,"currency":"USD"}'

echo
curl -s "$BASE/v1/webhook-deliveries?status=DELIVERED"
echo
```

Expected:

- The receiver logs a processed event and returns 2xx; the gateway's delivery becomes `DELIVERED`
  with `attempts: 1`.
- The receiver writes `processed_events` and `aggregate_state` in the same PostgreSQL database
  using its own Flyway history table `receiver_flyway_schema_history` (baselined at version 0).
- Repeated delivery of the same event is ignored by `event_id`; out-of-order events do not regress
  state.

To see retries reach `DEAD`, register an endpoint whose URL refuses connections (for example
`http://127.0.0.1:1/hooks`) and trigger a top-up; after `ledgerpay.webhooks.max-attempts` (default
5) it appears in:

```bash
curl -s "$BASE/v1/webhook-deliveries?status=DEAD"
```

## Reconciliation

Run a report for an ISO-8601 time window:

```bash
curl -s -X POST "http://localhost:8080/admin/reconciliation/run?from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z&repair=false" \
  -H "X-Admin-Token: dev-admin-token"

# Repair only MISSING_IN_LEDGER items; running it again changes nothing.
curl -s -X POST "http://localhost:8080/admin/reconciliation/run?from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z&repair=true" \
  -H "X-Admin-Token: dev-admin-token"
```

Categories: `MISSING_IN_LEDGER` (provider charge with no ledger transaction; repaired only when
`repair=true`), `MISSING_AT_PROVIDER`, `AMOUNT_MISMATCH`, `DUPLICATE_IN_LEDGER`, and `MATCHED`.
See `docs/DECISIONS.md` for an example of each. Reports are stored in `reconciliation_reports`.
Scheduled reconciliation is off by default (`ledgerpay.reconciliation.scheduled-enabled=false`);
lookback and repair-on-schedule are configurable.

## Schema migration

The Phase 8 expand/contract migration adds a mandatory `idempotency_keys.currency` column in
separate migrations and commits:

- `V9__idempotency_currency_expand.sql` — nullable column, application writes old plus new.
- `idempotency` backfill job — resumable, batched, idempotent, with a verification query.
- Read switch behind `LEDGERPAY_IDEMPOTENCY_CURRENCY_READ_ENABLED`.
- `V10__idempotency_currency_contract.sql` — `NOT NULL`, refusing to run if any `NULL` remains.

See [`docs/MIGRATION.md`](docs/MIGRATION.md) for deploy order, rollback notes for every step, and
the N-1/N+1 compatibility test matrix.

## Configuration reference

| Environment variable | Default | Purpose |
|---|---|---|
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | local Compose values | PostgreSQL connection |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka bootstrap |
| `LEDGERPAY_ADMIN_TOKEN` | none | Required `X-Admin-Token` for admin endpoints |
| `LEDGERPAY_RECEIPT_SECRET` | none | Signs payment receipts |
| `LEDGERPAY_IDEMPOTENCY_CURRENCY_READ_ENABLED` | `true` | Read/validate `idempotency_keys.currency`; `false` rolls back to old read path |
| `SPRING_PROFILES_ACTIVE` | `default` | `stripe` enables Stripe test mode |
| `STRIPE_SECRET_KEY` | none | Required with `stripe` profile; must start `sk_test_` |
| `LEDGERPAY_WEBHOOK_SECRET` | none | Receiver webhook verification secret |
| `RECEIVER_PORT` | `8081` | Receiver HTTP port |

## Known limitations

- Not an MPP implementation and not production-ready; no live payments, refunds, withdrawals,
  chargebacks, or currency conversion.
- The `client` Maven module is an empty scaffold; there is no Java CLI agent yet. Use `curl` as
  shown in the Quick demo.
- A single-node local stack only. Chaos kills containers but does not simulate network partitions,
  disk loss, clock skew, or multi-node Kafka/Postgres.
- `WebhookDispatcher` holds the delivery row lock while making the HTTP call. This prevents double
  attempts but bounds delivery throughput and assumes a short timeout. There is no admin API to
  replay `DEAD` deliveries; they are only listed.
- The resource catalogue is hardcoded in `application.yml`; there is no resource CRUD API.
- Client endpoints have no authentication or rate limiting; only admin endpoints check
  `X-Admin-Token`. There is no TLS termination in the local setup.
- Idempotency keys and outbox/delivery history are retained indefinitely; there is no cleanup job.
- The fake provider persists charges in PostgreSQL so restart/reconciliation tests are meaningful,
  but it is still a fake provider and not thread-blocking or production-like.
- Reconciliation is window-based and has only `MISSING_IN_LEDGER` repair; other categories are
  reported and require manual follow-up.
- `docs/CHAOS.md` reports are one-off local measurements and are gitignored; they are not capacity
  or latency guarantees.
