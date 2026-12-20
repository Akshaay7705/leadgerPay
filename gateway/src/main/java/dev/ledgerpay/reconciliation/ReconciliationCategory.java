package dev.ledgerpay.reconciliation;

public enum ReconciliationCategory {
    MATCHED,
    MISSING_IN_LEDGER,
    MISSING_AT_PROVIDER,
    AMOUNT_MISMATCH,
    DUPLICATE_IN_LEDGER
}
