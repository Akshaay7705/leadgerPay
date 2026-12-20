# Results

Recorded on 2026-12-20 on a local macOS machine (hostname `MacBook-Air-3`) with Java 21. Every
number below came from a command in this repository. Re-running the commands will produce
different timings and chaos request/fault counts; only the pass/fail outcomes are expected to be
stable.

A test-only race in `WebhookDeliveryTest` was fixed before these runs: the test Kafka topic is
recreated before each test, and the test consumer starts with `auto-offset-reset=earliest` so the
listener cannot miss an event produced right after partition assignment.

## Automated tests

Command:

```bash
export JAVA_HOME="$HOME/.jdks/jdk-21.0.13.1+2/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
./mvnw verify
```

Result: **BUILD SUCCESS**

| Module | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| gateway | 55 | 0 | 0 | 0 |
| receiver | 4 | 0 | 0 | 0 |
| **Total** | **59** | **0** | **0** | **0** |

Gateway test classes from this run:

| Test class | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| `GatewayApplicationTest` | 1 | 0 | 0 | 0 |
| `api.AdminInvariantsTest` | 3 | 0 | 0 | 0 |
| `api.EventsTest` | 3 | 0 | 0 | 0 |
| `api.PaymentFlowTest` | 11 | 0 | 0 | 0 |
| `api.ReconciliationTest` | 5 | 0 | 0 | 0 |
| `api.TopupFlowTest` | 4 | 0 | 0 | 0 |
| `api.WebhookEndpointTest` | 2 | 0 | 0 | 0 |
| `idempotency.IdempotencyCurrencyMigrationTest` | 4 | 0 | 0 | 0 |
| `ledger.LedgerServiceTest` | 7 | 0 | 0 | 0 |
| `outbox.OutboxPublisherTest` | 1 | 0 | 0 | 0 |
| `proof.ProofConcurrencyTest` | 1 | 0 | 0 | 0 |
| `proof.ProofPropertyTest` | 1 | 0 | 0 | 0 |
| `provider.FakePaymentProviderTest` | 4 | 0 | 0 | 0 |
| `provider.StripePaymentProviderTest` | 3 | 0 | 0 | 0 |
| `receiver.ReceiverWebhookTest` | 4 | 0 | 0 | 0 |
| `reconciliation.ReconciliationSchedulerTest` | 1 | 0 | 0 | 0 |
| `webhooks.WebhookDeliveryTest` | 3 | 0 | 0 | 0 |
| `webhooks.WebhookDispatcherBackoffTest` | 1 | 0 | 0 | 0 |

## Property and concurrency proofs

These run inside `./mvnw verify`.

- `ProofPropertyTest`: `@Property(tries = 12)`, 12 checks, 12 calls, 0 failures.
  Seed from this run: `-2337480116408217202` (shown in the jqwik output; use it to reproduce the
  same generated sequences).
- `ProofConcurrencyTest`: `THREADS = 200`, 1 test, 0 failures.

Reproduce only these two:

```bash
./mvnw -pl gateway -Dtest=ProofPropertyTest,ProofConcurrencyTest test
```

## Expand/contract migration compatibility

`IdempotencyCurrencyMigrationTest`: **4 tests, 0 failures, 0 errors**, covering application code
against schema versions `V8`, `V9`, and `V10` (resumable/idempotent backfill, contract guard,
read switch, and expand write compatibility).

Reproduce:

```bash
./mvnw -pl gateway -Dtest=IdempotencyCurrencyMigrationTest test
```

## Chaos run

Command:

```bash
./chaos/run.sh
```

Result: **Chaos run PASSED** (exit code 0)

Report written by the script (gitignored):
`chaos/reports/20261220T074952Z.md`

| Measurement | Value |
|---|---:|
| Logical payments requested | 100 |
| Logical payments succeeded | 100 |
| Logical payments failed | 0 |
| Payment HTTP requests sent | 310 |
| Duplicate/retry requests | 210 |
| Concurrent duplicate groups | 41 |
| Total SIGKILL events | 8 |
| Gateway kills | 4 |
| Kafka kills | 2 |
| Postgres kills | 2 |
| Invariants passed | 5 / 5 |
| Final reconciliation passed | true |
| Checker failures | none |

These counts are from this single run only; they are not throughput or latency claims. Re-run
`./chaos/run.sh` to generate a new report.
