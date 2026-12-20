You are helping me build LedgerPay, a portfolio project that shows correct handling of money-moving
systems under retries, crashes and concurrency. Treat correctness as more important than features.
I am a student and I must understand every file, so explain non-obvious decisions in docs/DECISIONS.md
and keep code simple and readable. Do not add features I did not ask for.

## Goal
An HTTP API where a client, including an AI agent, pays per request:
1. Client calls GET /v1/resources/{id} with no payment.
2. Server replies 402 Payment Required with a price and an invoice.
3. Client pays the invoice from a prepaid wallet via POST /v1/payments with an Idempotency-Key.
4. Server returns a signed receipt. Client repeats the GET with the receipt and gets 200.
Wallets are funded by top-ups through Stripe test mode. All money movement is recorded in an
append-only double-entry ledger in Postgres.

## Tech stack (fixed)
- Java 21, Maven (with wrapper), Spring Boot 3.x (use the latest stable 3.x; pin versions that compile).
- Postgres 16, Flyway migrations, plain JDBC via Spring JdbcClient/JdbcTemplate (NO JPA/Hibernate;
  I want to see the SQL).
- Kafka (apache/kafka official image, KRaft, single node) with spring-kafka.
- Stripe Java SDK, test mode only. Behind an interface (PaymentProvider) with two implementations:
  StripePaymentProvider and FakePaymentProvider. The default profile uses the fake so everything runs
  and tests pass offline. Stripe is enabled with SPRING_PROFILES_ACTIVE=stripe and STRIPE_SECRET_KEY.
- Tests: JUnit 5, AssertJ, jqwik (property-based), Testcontainers (Postgres and Kafka).
- Docker Compose for local infrastructure. GitHub Actions workflow running ./mvnw verify.

## Repo layout (multi-module Maven)
ledgerpay/
  pom.xml                  parent
  gateway/                 main Spring Boot app (API, ledger, outbox, dispatcher, reconciliation)
  receiver/                small Spring Boot app: example webhook receiver that verifies and dedupes
  client/                  small Java CLI "agent" that performs the 402 flow, including retries
  chaos/                   shell scripts and a Java invariant checker for crash and fault testing
  docs/                    DECISIONS.md, INVARIANTS.md, MIGRATION.md, CHAOS.md
  docker-compose.yml
  README.md

## Hard rules (never break)
1. Money is a long in minor units (cents) plus a 3-letter currency code. Never float or double.
2. Every write endpoint requires an Idempotency-Key header. Same key and same request body returns
   the stored response without repeating side effects. Same key and a different body returns 422.
   Same key still in progress returns 409. Keys are stored in Postgres, not memory.
3. Ledger is double-entry and append-only. Every ledger transaction has >= 2 entries and the signed
   entries sum to zero per currency. Enforce this IN THE DATABASE (deferred constraint trigger), not
   only in Java. Block UPDATE and DELETE on ledger tables with triggers.
4. Account balances are derived from entries. A cached balance table may exist but must be updated in
   the same DB transaction, and a nightly-style check must prove it equals the sum of entries.
   Wallet accounts can never go negative (CHECK constraint plus row lock).
5. Lock accounts in a consistent order (by id) to avoid deadlocks. Use short transactions.
6. Events are written to an outbox table in the SAME transaction as the ledger change. A separate
   publisher sends them to Kafka (at-least-once). Consumers must be idempotent.
7. Webhooks are signed with HMAC-SHA256 over "{timestamp}.{body}", header
   Ledgerpay-Signature: t=<unix>,v1=<hex>. Receivers reject bad signatures and timestamps older than
   5 minutes, compare with constant-time equality, and dedupe by event id.
8. No secrets in git. Config via environment variables. .env is gitignored. Provide .env.example.
9. Every claim in the README must be backed by a test or a script in the repo. Do not write
   performance numbers unless a script in the repo produced them.
10. After each phase: run ./mvnw verify, fix failures, then summarize what you changed, what you
    did NOT do, and any known gaps. Do not claim something works unless you ran it.

## Conventions
- Package root: dev.ledgerpay. Packages: api, ledger, idempotency, payments, provider, outbox,
  webhooks, reconciliation, common.
- Errors: JSON {"error":{"code":"...","message":"..."}} with correct HTTP status codes.
- Each ledger transaction has a unique business key (for example "topup:<paymentIntentId>" or
  "payment:<invoiceId>") with a unique constraint, so it can never be applied twice even if the
  idempotency layer is bypassed.

## Chart of accounts (seeded by migration)
- stripe_clearing   (asset)      money Stripe owes us / received via Stripe
- wallet:<id>       (liability)  customer prepaid balance, one per wallet
- revenue           (revenue)    earned from paid requests
Top-up of 500: DEBIT stripe_clearing 500, CREDIT wallet 500.
Payment of 200: DEBIT wallet 200, CREDIT revenue 200.