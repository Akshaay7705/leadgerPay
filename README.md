# LedgerPay

LedgerPay is a small portfolio project for practising correct money movement under retries,
crashes, and concurrency. The gateway exposes an HTTP API where a client funds a prepaid wallet
and pays per request. Every money movement is recorded in an append-only double-entry ledger in
PostgreSQL.

## What is implemented now

- Double-entry ledger with database-enforced invariants:
  - balanced transactions per currency, at least two entries per transaction
  - append-only transactions and entries (UPDATE, DELETE, TRUNCATE rejected by triggers)
  - unique business keys so a transaction cannot be applied twice
  - cached account balances checked against ledger entries
  - wallet balances can never go negative
- `GET /admin/invariants` protected by `X-Admin-Token`, reporting pass/fail per invariant.
- Wallet, top-up, and payment API:
  - `POST /v1/wallets` (requires `Idempotency-Key`)
  - `GET /v1/wallets/{id}`
  - `POST /v1/wallets/{id}/topups` (requires `Idempotency-Key`)
  - `GET /v1/resources/{id}` with 402 payment challenge and signed receipts
  - `POST /v1/payments` (requires `Idempotency-Key`)
- Payment providers behind `PaymentProvider`:
  - `FakePaymentProvider` is the default. It is in-memory, deterministic, and supports injected
    decline, timeout-after-success, and delay failures.
  - `StripePaymentProvider` uses Stripe test-mode PaymentIntents. It is enabled with
    `SPRING_PROFILES_ACTIVE=stripe` and refuses to start unless the secret key begins with
    `sk_test_`.
- Idempotency keys stored in PostgreSQL with request hashing, replay, conflict, and in-progress
  handling.
- Transactional outbox in PostgreSQL:
  - `outbox_events` rows for `payment.succeeded`, `topup.completed`, and `topup.failed` are
    inserted in the same database transaction as the ledger/state change.
  - `OutboxPublisher` polls unpublished rows with `FOR UPDATE SKIP LOCKED`, sends them to Kafka
    topic `ledgerpay.events` keyed by `aggregate_id`, and marks them published after the broker
    ack. Delivery is at-least-once.
- Webhook delivery:
  - `POST /v1/webhook-endpoints` (requires `Idempotency-Key`) registers a URL and returns its
    signing secret once.
  - `WebhookDispatcher` is an idempotent Kafka consumer. It creates one delivery per
    `(event_id, endpoint_id)`, signs each request with
    `Ledgerpay-Signature: t=<unix>,v1=<hex>` (HMAC-SHA256 over `"{timestamp}.{body}"`), retries
    with exponential backoff plus jitter up to `ledgerpay.webhooks.max-attempts` (default 5),
    records every attempt, and marks exhausted deliveries `DEAD`.
  - `GET /v1/webhook-deliveries?status=DEAD` lists deliveries, optionally filtered by status.
- `receiver` module:
  - `POST /hooks` verifies `Ledgerpay-Signature` with constant-time comparison, rejects
    timestamps outside 5 minutes, dedupes by `event_id`, ignores events with sequence less than or
    equal to the last applied sequence for the same `aggregate_id`, and returns 2xx only after its
    database transaction commits.
- Reconciliation:
  - `POST /admin/reconciliation/run?from=&to=&repair=false` (protected by `X-Admin-Token`)
    compares provider charges in the window with completed top-ups and `topup:<charge_id>` ledger
    transactions. It returns and stores the report in `reconciliation_reports`.
  - Categories: `MATCHED`, `MISSING_IN_LEDGER`, `MISSING_AT_PROVIDER`, `AMOUNT_MISMATCH`, and
    `DUPLICATE_IN_LEDGER`.
  - With `repair=true`, only `MISSING_IN_LEDGER` items are repaired by calling
    `TopupService.recoverCharge`, which posts the ledger transaction with the same business key
    `topup:<provider_charge_id>`. Repair is idempotent; no other category is changed.
  - Scheduled runs are off by default; enable with `ledgerpay.reconciliation.scheduled-enabled=true`
    (window lookback and schedule repair are configurable).
- Hardcoded resource catalogue configured in `gateway/src/main/resources/application.yml`.
- Not implemented yet: client module and chaos tooling.

See `docs/DECISIONS.md` for non-obvious choices and `docs/INVARIANTS.md` for where each invariant
is enforced and tested.

## Requirements

- Java 21
- Docker (for PostgreSQL 16 and Kafka via Docker Compose, and for Testcontainers)
- `curl`, `sed`, and `date` as used below

## Run the gateway

Start PostgreSQL and Kafka:

```bash
docker compose up -d
```

Set the required secrets and start the gateway with the default fake payment provider:

```bash
export LEDGERPAY_ADMIN_TOKEN=dev-admin-token
export LEDGERPAY_RECEIPT_SECRET=dev-receipt-secret
./mvnw -pl gateway spring-boot:run
```

`LEDGERPAY_ADMIN_TOKEN` protects `GET /admin/invariants`. `LEDGERPAY_RECEIPT_SECRET` signs payment
receipts. Neither has a default in git. Database defaults match `docker-compose.yml`
(`ledgerpay`/`ledgerpay` on `localhost:5432`) and Kafka defaults to `localhost:9092`; override with
`KAFKA_BOOTSTRAP_SERVERS` if needed.

## Quick demo

Run these commands in a second terminal while the gateway is running. The demo creates a wallet,
tops it up through the fake provider, completes the 402 payment flow, verifies that the receipt is
single-use, and checks the ledger invariants.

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

# 8. Ledger invariants still pass.
curl -s -H "X-Admin-Token: dev-admin-token" "$BASE/admin/invariants"

echo
```

Expected key results:

- Step 2 returns `status` `COMPLETED`, a `topup_id`, and a `provider_charge_id`.
- Step 3 returns HTTP `402` with `WWW-Authenticate: Payment realm=ledgerpay` and JSON containing
  `invoice_id`, `amount_minor` (`200`), `currency` (`USD`), `pay_url`, and `expires_at`.
- Step 4 returns a signed `receipt`.
- Step 5 returns `{"id":"report",...}` with HTTP `200`.
- Step 6 returns HTTP `402`; the receipt is consumed after first use.
- Step 7 returns `balance_minor` and `derived_balance_minor` both equal to `300`.
- Step 8 returns `"passed":true` with all four checks passing.

## Event -> Kafka -> receiver demo

This demo shows a top-up event flowing from the gateway's outbox through Kafka to the receiver.
Start the gateway first as described above, then run the steps below.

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

- The receiver prints a log line like
  `Processed webhook event ... type=topup.completed aggregate=<wallet_id> sequence=...`.
- `GET /v1/webhook-deliveries?status=DELIVERED` shows the delivery with `status` `DELIVERED` and
  `attempts` `1`.
- The receiver wrote the event to `processed_events` and updated `aggregate_state` for the wallet in
  the same PostgreSQL database (using its own Flyway history table
  `receiver_flyway_schema_history`, baselined at version 0 so it can share the database).

To see retries reach `DEAD`, register an endpoint whose URL refuses connections (for example
`http://127.0.0.1:1/hooks`) and trigger a top-up; after the configured attempts
(`ledgerpay.webhooks.max-attempts`, default 5), it appears in:

```bash
curl -s "$BASE/v1/webhook-deliveries?status=DEAD"
```

## Reconciliation

Run a reconciliation report for a time window (ISO-8601 instants):

```bash
curl -s -X POST "http://localhost:8080/admin/reconciliation/run?from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z&repair=false" \
  -H "X-Admin-Token: dev-admin-token"

# Repair only MISSING_IN_LEDGER items; running it again changes nothing.
curl -s -X POST "http://localhost:8080/admin/reconciliation/run?from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z&repair=true" \
  -H "X-Admin-Token: dev-admin-token"
```

The response contains `report_id`, `from`, `to`, `repair`, `generated_at`, `summary` counts, and
`items`. Each item has a `category`:

- `MATCHED`: provider charge, completed top-up, and ledger transaction agree.
- `MISSING_IN_LEDGER`: the provider has a charge, but we have no matching ledger transaction (for
  example a crash after provider success and before our final database transaction). Repaired when
  `repair=true`.
- `MISSING_AT_PROVIDER`: we have a completed top-up or ledger transaction, but the provider has no
  matching charge in the window. Reported only.
- `AMOUNT_MISMATCH`: provider amount or currency differs from our top-up or ledger amount/currency.
  Reported only.
- `DUPLICATE_IN_LEDGER`: the `topup:<provider_charge_id>` ledger transaction has more than the
  expected two entries. Reported only.

`docs/DECISIONS.md` gives a concrete example of every category. Every report is stored in
`reconciliation_reports` as JSONB.

## Run against Stripe test mode

Set the `stripe` profile and a Stripe **test** secret key. The key must begin with `sk_test_` or
the gateway refuses to start.

```bash
docker compose up -d
export SPRING_PROFILES_ACTIVE=stripe
export STRIPE_SECRET_KEY=sk_test_replace_with_your_test_key
export LEDGERPAY_ADMIN_TOKEN=dev-admin-token
export LEDGERPAY_RECEIPT_SECRET=dev-receipt-secret
./mvnw -pl gateway spring-boot:run
```

Then run the same Quick demo commands above. During step 2, `POST /v1/wallets/{id}/topups` calls
Stripe in test mode with:

- a PaymentIntent for `amount_minor` in the wallet currency
- `payment_method` `pm_card_visa` and `confirm=true`
- `automatic_payment_methods.enabled=true` with `allow_redirects=never`
- metadata `wallet_id` and `topup_id`
- the request's `Idempotency-Key` passed to Stripe via `RequestOptions`

A successful Stripe PaymentIntent is recorded in the ledger with business key
`topup:<provider_charge_id>`. The fake provider remains the default when the `stripe` profile is
not active, so tests and offline development do not need a Stripe key.

## Tests

Run the full verification build:

```bash
./mvnw verify
```

The gateway integration tests use Testcontainers with PostgreSQL 16 and Kafka (plus the fake
payment provider). They cover the ledger invariants (including raw SQL attempts to break them), the
admin endpoint, the end-to-end 402 payment flow, single-use and reusable receipts, receipt
tampering, duplicate payment prevention with different idempotency keys, insufficient funds,
expired invoices, unknown wallets, idempotency replay/conflict handling, top-up success, decline,
timeout-after-success recovery without double crediting, idempotent top-up replay, outbox event
creation for `topup.completed`, `topup.failed`, and `payment.succeeded`, outbox publishing to Kafka,
a publisher crash after the Kafka ack producing a duplicate message with no duplicate downstream
delivery, webhook endpoint secret creation and idempotency, signed webhook delivery, retry attempts
ending in `DEAD`, the `GET /v1/webhook-deliveries?status=DEAD` endpoint, and an event flowing
through the real Kafka listener to an HTTP endpoint, reconciliation detection and repair for a
provider success with a crash before the ledger commit, idempotent repeated repair, amount
mismatch reporting without changes, missing-at-provider reporting, duplicate-in-ledger reporting,
the admin token and window validation for the reconciliation endpoint, and scheduled
reconciliation configuration. Unit tests cover fake-provider failure
injection, Stripe test-mode parameter/key validation, webhook exponential backoff with jitter, and
the reconciliation scheduler flag.

The receiver tests use Testcontainers with PostgreSQL 16 and cover valid signed processing,
duplicate delivery processed once, tampered body and wrong signature rejection, old timestamp
rejection, and out-of-order events not regressing aggregate state.
