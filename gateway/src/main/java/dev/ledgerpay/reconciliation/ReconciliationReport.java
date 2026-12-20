package dev.ledgerpay.reconciliation;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ReconciliationReport(
        UUID reportId,
        Instant from,
        Instant to,
        boolean repair,
        Instant generatedAt,
        ReconciliationSummary summary,
        List<ReconciliationItem> items) {
}
