package dev.ledgerpay.reconciliation;

import java.util.UUID;

public record ReconciliationItem(
        ReconciliationCategory category,
        String providerChargeId,
        UUID topupId,
        UUID walletId,
        Long amountMinor,
        String currency,
        boolean repaired,
        String repairError,
        String message) {
}
