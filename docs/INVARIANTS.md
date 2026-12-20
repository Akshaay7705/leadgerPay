# Invariants

Each invariant lists where it is enforced and the automated test that proves it.
Tests use a real PostgreSQL 16 container, not an in-memory database.

| Invariant | Enforced by | Proven by |
|---|---|---|
| Every ledger transaction has at least two entries | Deferred constraint trigger `ledger_transactions_min_entries` in `V2__ledger_schema.sql` | `LedgerServiceTest.balancedPostCreatesEntriesAndUpdatesBalances`, `LedgerServiceTest.unbalancedPostIsRejectedByDatabase` |
| A transaction's DEBIT and CREDIT entries sum to zero per currency | Deferred constraint trigger `ledger_entries_balanced` in `V2__ledger_schema.sql` | `LedgerServiceTest.unbalancedPostIsRejectedByDatabase` (raw SQL, bypasses Java) |
| The global signed sum of entries is zero | Consequence of the per-transaction trigger; checked by `InvariantService.globalSumZero` | `AdminInvariantsTest.adminEndpointReportsAllInvariantsPass` |
| Ledger transactions and entries are append-only (no UPDATE, DELETE, TRUNCATE) | Triggers `ledger_transactions_no_update_delete`, `ledger_transactions_no_truncate`, `ledger_entries_no_update_delete`, `ledger_entries_no_truncate` in `V2__ledger_schema.sql` | `LedgerServiceTest.ledgerTablesRejectUpdateDeleteAndTruncate` |
| A business key can only be posted once | Unique constraint on `ledger_transactions.business_key` plus `ON CONFLICT DO NOTHING` in `LedgerService.post` | `LedgerServiceTest.duplicateBusinessKeyDoesNotDoublePost`, `PaymentFlowTest.payingSameInvoiceTwiceDoesNotChargeTwice` |
| An invoice is charged at most once | Invoice row locked with `FOR UPDATE`, plus ledger business key `payment:<invoice_id>` | `PaymentFlowTest.payingSameInvoiceTwiceDoesNotChargeTwice` |
| A payment receipt is authentic and bound to its resource | HMAC-SHA256 receipt in `ReceiptService`, constant-time verification, signed `resourceId`, expiry check | `PaymentFlowTest.tamperedReceiptIsRejected` |
| A single-use receipt grants access at most once | `invoices.status` changes `PAID` to `CONSUMED` under a `FOR UPDATE` lock in `ResourceAccessService` | `PaymentFlowTest.fullPaymentFlowIsSingleUse` |
| A provider charge credits a wallet at most once | Unique ledger business key `topup:<provider_charge_id>`, `topups.provider_charge_id` unique, and top-up row lock in `TopupService.recoverCharge` | `TopupFlowTest.successfulTopupCreditsWalletAndReplaysIdempotently`, `TopupFlowTest.timeoutAfterSuccessIsRecoverableAndNeverDoubled` |
| A declined or timed-out top-up posts no ledger entry | `TopupService` marks the top-up `FAILED` without posting; recovery posts later only from a succeeded provider charge | `TopupFlowTest.declinedTopupMarksFailedAndDoesNotCredit`, `TopupFlowTest.timeoutAfterSuccessIsRecoverableAndNeverDoubled` |
| A completed top-up has a provider charge id | `CHECK (status <> 'COMPLETED' OR provider_charge_id IS NOT NULL)` in `V5__topups_schema.sql` | `TopupFlowTest.successfulTopupCreditsWalletAndReplaysIdempotently`, `TopupFlowTest.timeoutAfterSuccessIsRecoverableAndNeverDoubled` |
| Outbox events commit atomically with the change they describe | `OutboxService.enqueue` requires an existing transaction (`Propagation.MANDATORY`) and is called inside the ledger/status transaction | `EventsTest.completedTopupEnqueuesOneOutboxEventAndReplayDoesNotDuplicateIt`, `EventsTest.paymentSucceededIsEmittedOnceAndFailedPaymentEmitsNothing` |
| A failed payment or declined top-up emits no ledger change; its event matches the actual state change | Payment failure rolls back the whole transaction; declined/timed-out top-up marks `FAILED` and emits `topup.failed` in one transaction, with no ledger entry | `EventsTest.paymentSucceededIsEmittedOnceAndFailedPaymentEmitsNothing`, `EventsTest.declinedAndTimedOutTopupsEnqueueFailedEventsAndRecoveryEnqueuesCompleted` |
| At-least-once publishing cannot duplicate a webhook delivery or a receiver effect | Publisher re-sends after a crash before `published_at`; `webhook_deliveries` has `UNIQUE (event_id, endpoint_id)`; receiver has `processed_events.event_id` primary key | `OutboxPublisherTest.crashBetweenKafkaSendAndPublishMarkCausesDuplicateMessageButNoDuplicateDelivery`, `ReceiverWebhookTest.validEventIsProcessedAndDuplicateDeliveryIsProcessedOnce` |
| Webhook bodies cannot be tampered with and old signatures are rejected | `WebhookSigner` signs `"{timestamp}.{body}"`; receiver checks HMAC constant-time and rejects timestamps outside 5 minutes before writing anything | `ReceiverWebhookTest.tamperedBodyAndWrongSignatureAreRejected`, `ReceiverWebhookTest.oldTimestampIsRejected`, `WebhookDeliveryTest.dispatcherDeliversSignedWebhookAndDuplicateEventCreatesNoSecondEffect` |
| Out-of-order events cannot regress receiver state | `aggregate_state` is locked `FOR UPDATE`; events with `sequence <= last_sequence` return `stale` without updating state | `ReceiverWebhookTest.outOfOrderEventDoesNotRegressState` |
| Failed webhook deliveries are retried with bounded attempts and end `DEAD` | `WebhookDispatcher` records each attempt, computes capped exponential backoff plus jitter, and marks `DEAD` at `max-attempts` | `WebhookDeliveryTest.failedDeliveryRetriesThenBecomesDeadAndIsListed`, `WebhookDispatcherBackoffTest.backoffGrowsExponentiallyWithJitterAndIsCapped` |
| Kafka carries events from gateway to webhook receiver path | `OutboxPublisher` sends to `ledgerpay.events` keyed by `aggregate_id`; `@KafkaListener` consumer in `WebhookDispatcher` creates deliveries | `WebhookDeliveryTest.eventFlowsThroughKafkaListenerToWebhookEndpoint`, `OutboxPublisherTest.crashBetweenKafkaSendAndPublishMarkCausesDuplicateMessageButNoDuplicateDelivery` |
| Cached account balances equal the sum of entries | `LedgerService.post` updates `account_balances` in the same transaction; `InvariantService.cachedBalancesMatchEntries` detects drift | `LedgerServiceTest.balancedPostCreatesEntriesAndUpdatesBalances`, `AdminInvariantsTest.invariantDetectsCachedBalanceDrift`, `AdminInvariantsTest.adminEndpointReportsAllInvariantsPass` |
| Total money is conserved: wallet balances plus revenue equal completed top-ups per currency | `InvariantService.moneyConserved`; top-ups and ledger changes are in the same database transaction | `AdminInvariantsTest.adminEndpointReportsAllInvariantsPass`, `ProofPropertyTest.randomOperationSequencesPreserveInvariants`, `ProofConcurrencyTest.twoHundredThreadsPreserveInvariants`, chaos `InvariantChecker` |
| Reconciliation detects provider success without a ledger entry and repairs only that category | `ReconciliationService` classifies provider/topup/ledger views; `repair=true` calls `TopupService.recoverCharge` only for `MISSING_IN_LEDGER`, which posts the same `topup:<provider_charge_id>` business key atomically | `ReconciliationTest.crashBeforeLedgerCommitIsDetectedAndRepairedIdempotently`, `ReconciliationTest.amountMismatchIsReportedButNotChanged`, `ReconciliationTest.completedTopupMissingAtProviderIsReportedAndNotChanged`, `ReconciliationTest.duplicateLedgerEntriesAreReportedAndNotChanged` |
| Repair is idempotent and never changes mismatch/missing-provider/duplicate items | Unique ledger business key and locked top-up make `recoverCharge` a no-op after the first repair; only `MISSING_IN_LEDGER` items are passed to it | `ReconciliationTest.crashBeforeLedgerCommitIsDetectedAndRepairedIdempotently`, `ReconciliationTest.amountMismatchIsReportedButNotChanged` |
| Reconciliation reports are stored and scheduled runs are configurable | `reconciliation_reports` stores the report JSONB; `ReconciliationScheduler` returns immediately when `scheduled-enabled=false` | `ReconciliationTest.crashBeforeLedgerCommitIsDetectedAndRepairedIdempotently`, `ReconciliationSchedulerTest.disabledSchedulerDoesNothingAndEnabledSchedulerUsesLookbackWindow` |
| Wallet balances can never be negative | `account_balances.balance_minor >= 0` CHECK, account balance rows locked with `FOR UPDATE`, and `LedgerService` rejects negative results; `InvariantService.noNegativeWallet` reports it | `LedgerServiceTest.overdraftIsRejected` |
| Every write endpoint requires an Idempotency-Key; same key and same body replays stored response without repeating effects | `IdempotencyService.claim` stores keys in PostgreSQL; write services check `claim.replayed()` before side effects | `PaymentFlowTest.idempotencyKeyReplaysAndRejectsDifferentBody`, `PaymentFlowTest.missingIdempotencyKeyIsRejected`, `TopupFlowTest.successfulTopupCreditsWalletAndReplaysIdempotently`, `WebhookEndpointTest.createEndpointReturnsSecretOnceAndReplaysIdempotently` |
| Same key with a different body (or known different currency) returns 422; same key still in progress returns 409 | Request hash comparison and currency check in `IdempotencyService.claim`; lease check under `FOR UPDATE` | `PaymentFlowTest.idempotencyKeyReplaysAndRejectsDifferentBody`, `PaymentFlowTest.inProgressIdempotencyKeyReturnsConflict`, `IdempotencyCurrencyMigrationTest.readSwitchCodeWorksAgainstExpandedAndContractedSchemas` |
| Concurrent/repeated random operation sequences preserve ledger invariants and at-most-one effect per key | Database constraints plus service-level idempotency; verified by property and concurrency tests | `ProofPropertyTest.randomOperationSequencesPreserveInvariants`, `ProofConcurrencyTest.twoHundredThreadsPreserveInvariants` |
| Accounts are locked in a consistent order to avoid deadlocks | `LedgerService.post` sorts balance keys by `(account_id, currency)` before locking | `LedgerServiceTest.concurrentOppositePostsDoNotDeadlock` |
| A transaction cannot exist without entries | Deferred constraint trigger `ledger_transactions_min_entries` | `LedgerServiceTest.balancedPostCreatesEntriesAndUpdatesBalances` and the database rejects empty transactions at commit |

## Balance convention

`account_balances.balance_minor` is a natural balance:

- Asset accounts (`stripe_clearing`): debits increase the balance, credits decrease it.
- Liability and revenue accounts (`wallet:<id>`, `revenue`): credits increase the balance, debits decrease it.

All current chart-of-accounts balances are therefore nonnegative, so the table has a global
`CHECK (balance_minor >= 0)`. Wallet accounts are identified by the `wallet:` code prefix.

## Running the checks

With the gateway running and `LEDGERPAY_ADMIN_TOKEN` set:

```bash
curl -H "X-Admin-Token: $LEDGERPAY_ADMIN_TOKEN" http://localhost:8080/admin/invariants
```

The response reports `passed` overall and one `passed` flag per named check.


## Proof and chaos checks

- `ProofPropertyTest` (jqwik) runs random sequences of wallet creation, top-ups, payments, and
  duplicate/retried requests against a fresh PostgreSQL container and checks invariants,
  response consistency for each idempotency key, at-most-one effect per key, and key cleanup.
- `ProofConcurrencyTest` runs 200 threads over shared wallets with random top-ups, payments, and
  duplicate keys, then checks the same invariants and at-most-one effect per key.
- `chaos/run.sh` kills the gateway, Kafka, and PostgreSQL containers with `SIGKILL` while load
  runs, then checks `/admin/invariants` and reconciliation. It is a script in the repo, not a fixed
  benchmark; see `docs/CHAOS.md`.
- `IdempotencyCurrencyMigrationTest` proves the Phase 8 expand/contract migration is safe when each
  application step runs against schema versions N-1 and N+1. See `docs/MIGRATION.md`.
