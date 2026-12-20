package dev.ledgerpay.api;

import java.time.Instant;
import java.util.UUID;

public record PaymentRequiredResponse(
        UUID invoiceId,
        long amountMinor,
        String currency,
        String payUrl,
        Instant expiresAt) {
}
