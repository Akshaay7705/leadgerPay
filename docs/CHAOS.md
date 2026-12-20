# Chaos testing

`chaos/run.sh` runs a fault-injection exercise against the gateway, PostgreSQL, and Kafka. It is a
correctness check, not a benchmark: the report records what the script observed on this machine
for that run and is written under `chaos/reports/` (gitignored).

## What it runs

1. Builds the `chaos` module (`LoadGenerator`, `InvariantChecker`).
2. Starts an isolated Docker Compose project (`ledgerpay-chaos`) on ports `15432` (Postgres),
   `19092` (Kafka), `18080` (gateway), with a fresh volume, so it does not touch a normal local
   stack on `5432/9092/8080`. It removes the project and volume on exit.
3. Creates and funds a set of wallets (`WALLET_COUNT`, default 10, each with `FUNDING_MINOR`
   default 100000 minor units) using the real HTTP API and fake payment provider.
4. Runs `LoadGenerator load` with concurrent payments. Each logical payment has a unique
   idempotency key and the generator schedules duplicate requests with random delays (including
   retries after transport errors/5xx) to exercise replay, 409 in-progress, and duplicate
   suppression.
5. While load runs, a killer loop selects a random fault from a shuffled deck containing
   `gateway, gateway, kafka, postgres` and sends `SIGKILL` to the container. It restarts the
   container and waits for health. List load does not require Kafka, so Kafka recovery does not
   block the next scheduled fault; the post-load restore waits for Kafka before checking results.
6. After load finishes, restores the stack and runs `InvariantChecker`:
   - `GET /admin/invariants` (protected by `LEDGERPAY_ADMIN_TOKEN`) and checks all five named
     invariants.
   - `POST /admin/reconciliation/run?...&repair=true`, then a final `repair=false` run, checking
     that the final reconciliation has no problem categories.
7. Writes a Markdown report plus raw logs/JSON under `chaos/reports/<UTC timestamp>.md` and
   `chaos/reports/<UTC timestamp>/`.

## How to run

Requirements: Java 21, Docker Compose, `curl`, `bash`. The script sources `.env` if present.

```bash
export JAVA_HOME=/path/to/jdk-21   # if Java 21 is not already the default
./chaos/run.sh
```

Useful overrides (environment variables):

| Variable | Default | Meaning |
|---|---|---|
| `PAYMENTS` | `100` | Logical payments requested |
| `WORKERS` | `2` | Concurrent payment threads |
| `PACE_MIN_MS`, `PACE_MAX_MS` | `250`, `550` | Per-payment pacing |
| `WALLET_COUNT` | `10` | Wallets created and funded |
| `FUNDING_MINOR` | `100000` | Funding per wallet in minor units |
| `KILL_MIN_MS`, `KILL_MAX_MS` | `1200`, `2500` | Fault interval range |
| `LOAD_TIMEOUT_SECONDS` | `240` | Load-generator deadline |
| `CHAOS_POSTGRES_PORT`, `CHAOS_KAFKA_PORT`, `CHAOS_GATEWAY_PORT` | `15432`, `19092`, `18080` | Isolated host ports |
| `COMPOSE_PROJECT` | `ledgerpay-chaos` | Isolated Compose project name |

The script exits non-zero if the load generator fails, the stack does not become healthy again, or
any invariant/reconciliation check fails. The report includes the exact kill log, load metrics,
invariant results, and both reconciliation reports.

## What the checks mean

- **Invariants**: the same five checks exposed by `GET /admin/invariants`:
  `global_sum_zero`, `transactions_balanced`, `cached_balances_match_entries`,
  `no_negative_wallet`, `money_conserved`. See `docs/INVARIANTS.md`.
- **Reconciliation**: after chaos, the repair run may repair `MISSING_IN_LEDGER` items left by a
  kill between provider success and final database commit. The final `repair=false` run must show
  `MISSING_IN_LEDGER = 0` and no other problem categories; every provider charge in the window
  must match the ledger. Repair itself is idempotent.

## Known limitations of the chaos tool

- It kills containers with `SIGKILL`; it does not simulate network partitions, packet loss, clock
  skew, disk corruption, or multi-node Kafka/Postgres.
- It is a local Docker Compose exercise and is not part of `./mvnw verify` or CI.
- Numbers in reports are from one run on one machine; do not treat them as capacity or latency
  claims.
- The invariant checker checks the final state; the load generator separately checks that every
  successful response for a given idempotency key is identical and that each logical payment
  produced at most one effect.
