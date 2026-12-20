# Schema migration (expand / contract)

Phase 8A demonstrates an expand/contract migration with Flyway, split into separate migrations
and commits:

Target chosen: **add a mandatory `currency` column to `idempotency_keys`** (idempotency scope
handling). We did **not** rename `ledger_entries.amount_minor` to `amount_cents_v2`, because
`ledger_entries` is append-only and the `V2` triggers reject `UPDATE`; a resumable backfill would
have to update existing ledger rows, which would weaken the append-only guarantee.

The new column records the currency scope of the idempotency key:

- `POST /v1/wallets` stores the created wallet currency.
- `POST /v1/wallets/{id}/topups` stores the top-up currency.
- `POST /v1/payments` stores the invoice currency.
- `POST /v1/webhook-endpoints` and legacy rows that cannot be derived use the ISO 4217 sentinel
  `XXX` ("no currency").

The primary key stays `(endpoint, idempotency_key)`. Currency is an attribute/scope checked on
replay, not a partition of the key: reusing a key with a different currency is a `422
idempotency_key_conflict`, not a new operation.

## Step 1 — Expand (commit `a727d1d`)

Migration: `gateway/src/main/resources/db/migration/V9__idempotency_currency_expand.sql`

```sql
ALTER TABLE idempotency_keys ADD COLUMN currency char(3);
ALTER TABLE idempotency_keys
    ADD CONSTRAINT idempotency_keys_currency_format
    CHECK (currency IS NULL OR currency ~ '^[A-Z]{3}$');
```

Application change: `IdempotencyService.claim` now accepts the request currency and writes the old
columns plus the new `currency` column. It detects whether the column exists, so this same code
also runs against a schema that has not applied `V9` yet.

Deploy order:

1. Apply `V9` (nullable column; old application still writes without it and is unaffected).
2. Deploy the application version that writes both old columns and `currency`.
3. Rows created before/during the rollout have `currency IS NULL`; that is expected until the
   backfill.

Rollback:

- Application: roll back to the previous app version. It inserts without `currency`, which remains
  nullable and allowed.
- Schema (optional, only if rolling back before the read switch/contract):
  ```sql
  ALTER TABLE idempotency_keys DROP COLUMN currency;
  ```
  Flyway Community has no automatic undo; run this manually if you decide to remove the expanded
  column. Do not drop it if any application version reads it or after the contract has shipped.

## Step 2 — Backfill (commit `d2c22cf`)

Code:

- `IdempotencyCurrencyBackfill` scans `WHERE currency IS NULL` in batches ordered by
  `(endpoint, idempotency_key)`, derives the currency (response `currency`, or `invoices.currency`
  for a payment response containing `invoice_id`), commits one transaction per batch, and never
  overwrites a non-null value.
- It is **resumable** (re-running continues with remaining `NULL` rows after a crash) and
  **idempotent** (a finished run updates zero rows on the next run).
- Verification query (`IdempotencyCurrencyBackfill.countUnbackfilled()`):
  ```sql
  SELECT count(*) FROM idempotency_keys WHERE currency IS NULL;
  ```
  The migration is ready for contract only when this returns `0`.

Run the job with the opt-in runner:

```bash
LEDGERPAY_ADMIN_TOKEN=dev-admin-token \
LEDGERPAY_RECEIPT_SECRET=dev-receipt-secret \
./mvnw -pl gateway spring-boot:run \
  -Dspring-boot.run.arguments="--ledgerpay.idempotency.backfill.run-on-startup=true --ledgerpay.idempotency.backfill.batch-size=500 --spring.flyway.target=9"
```

`--spring.flyway.target=9` is only needed when running a final artifact that already contains
`V10` against a database at `V9`; in a real progressive rollout the contract migration has not
been deployed yet. Stop the process after the log line `Idempotency currency backfill finished`.
The runner fails fast if any `NULL` rows remain.

Note: rows created by a pre-expand application version after a batch has already passed them will
still be `NULL`. Run the backfill after all old application instances are drained (or run it again
until the verification query returns `0`).

Rollback:

- No schema change and no destructive side effect. Simply stop/ignore the job. Existing non-null
  currencies can stay; the verification query still works. If you re-expand the same step, re-run
  the job to fill any remaining `NULL` rows.

## Step 3 — Read switch (commit `9e018a6`)

Config flag:

- `ledgerpay.idempotency.currency-read-enabled` / environment
  `LEDGERPAY_IDEMPOTENCY_CURRENCY_READ_ENABLED`.
- `application.yml` sets the default to `${LEDGERPAY_IDEMPOTENCY_CURRENCY_READ_ENABLED:true}`.
  Set it to `false` to roll back to the old `SELECT` without redeploying.

Behaviour when on:

- `SELECT` includes `currency`.
- A stored known currency (`USD`, `EUR`, ...) that differs from the request currency returns
  `422 idempotency_key_conflict`.
- A row with `currency IS NULL` (not backfilled yet) or `XXX` (unknown/currencyless legacy row) is
  treated as unknown and does not block replay. This makes the read switch safe on the expanded
  schema before backfill completes.
- If the column does not exist at all (old schema), the service falls back to the old read path
  even when the flag is on, so a forward-deployed app is safe during a rolling rollout.

Rollback: set `LEDGERPAY_IDEMPOTENCY_CURRENCY_READ_ENABLED=false` and restart. The old read path
does not select or validate `currency`. Contract is not required for this rollback.

## Step 4 — Contract (commit `c93269e`)

Migration: `gateway/src/main/resources/db/migration/V10__idempotency_currency_contract.sql`

```sql
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM idempotency_keys WHERE currency IS NULL) THEN
        RAISE EXCEPTION 'idempotency_keys.currency still has NULL rows; run the backfill job before applying V10';
    END IF;
END;
$$;

ALTER TABLE idempotency_keys ALTER COLUMN currency SET NOT NULL;
```

Deploy order:

1. Confirm the verification query returns `0` and that every application instance now writes
   `currency` (Step 1 deployed and Step 2 completed).
2. Apply `V10` (Flyway runs it on the next deployment). It refuses with an explicit message if any
   `NULL` row remains.
3. No old column is dropped in this target; "contract" is enforcing `NOT NULL` on the new column.

Rollback:

- Schema:
  ```sql
  ALTER TABLE idempotency_keys ALTER COLUMN currency DROP NOT NULL;
  ```
  If `V10` already succeeded in Flyway history, do not edit history in production; run the reverse
  `ALTER` manually and record it as an out-of-band change. The previous application version
  already writes `currency` (Step 1), so it remains compatible with either nullability.
- Application/read: set `LEDGERPAY_IDEMPOTENCY_CURRENCY_READ_ENABLED=false` as in Step 3.
- Backfill data is harmless to keep.

## Deploy-step compatibility tests

`gateway/src/test/java/dev/ledgerpay/idempotency/IdempotencyCurrencyMigrationTest.java` starts a
real PostgreSQL 16 Testcontainer, resets the schema, migrates with Flyway to a target version
(`V8` baseline, `V9` expanded, `V10` contracted), constructs the application's
`IdempotencyService` / `IdempotencyCurrencyBackfill`, and asserts:

| Test | Application code | Schemas checked | What it proves |
|---|---|---|---|
| `expandWriteCodeWorksAgainstBaselineAndContractedSchemas` | Step 1 write path | `V8` (N-1), `V9`, `V10` (N+1) | New app works before the expand migration and still writes `currency` after contract |
| `readSwitchCodeWorksAgainstExpandedAndContractedSchemas` | Step 3 read path | `V9` (N-1), `V10` (N+1) | Flag-on reads tolerate null legacy rows on expanded schema, validate mismatches after contract, and flag-off rollback still works |
| `backfillIsBatchedResumableAndIdempotent` | Step 2 job | `V9` | Batches commit, a restarted job resumes remaining rows, re-running changes nothing, and derivation handles wallet/top-up/payment/hook/in-progress rows |
| `contractRefusesToRunBeforeBackfillAndWorksAfter` | Step 4 migration | `V9` -> `V10` | `V10` fails while any `NULL` exists and succeeds after backfill |

Run just this test with:

```bash
./mvnw -pl gateway -Dtest=IdempotencyCurrencyMigrationTest test
```

## Local end-to-end walkthrough

With the final repository and a fresh database, Flyway applies all of `V1` through `V10` on an
empty database, so there are no `NULL` rows to backfill. To watch the steps on an existing
database, apply the migrations progressively with Flyway target:

```bash
# 1. Expand only
./mvnw -pl gateway spring-boot:run \
  -Dspring-boot.run.arguments="--spring.flyway.target=9"

# 2. Backfill (stop the app above first)
./mvnw -pl gateway spring-boot:run \
  -Dspring-boot.run.arguments="--spring.flyway.target=9 --ledgerpay.idempotency.backfill.run-on-startup=true"

# Verify with psql: SELECT count(*) FROM idempotency_keys WHERE currency IS NULL;

# 3. Read switch: deploy the normal app with the flag on/off
# 4. Contract: run the app normally (Flyway applies V10) and verify /admin/invariants
```
