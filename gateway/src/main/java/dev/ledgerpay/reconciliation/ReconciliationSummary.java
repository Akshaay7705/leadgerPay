package dev.ledgerpay.reconciliation;

public record ReconciliationSummary(
        long matched,
        long missingInLedger,
        long missingAtProvider,
        long amountMismatch,
        long duplicateInLedger,
        long repaired) {
}
