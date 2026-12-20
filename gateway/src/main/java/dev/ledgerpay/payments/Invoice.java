package dev.ledgerpay.payments;

import java.time.Instant;
import java.util.UUID;

public record Invoice(
        UUID id,
        String resourceId,
        long amountMinor,
        String currency,
        String status,
        Instant expiresAt,
        UUID paidWalletId,
        Instant receiptExpiresAt) {
}
