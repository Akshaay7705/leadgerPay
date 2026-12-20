package dev.ledgerpay.api;

import java.time.Instant;
import java.util.UUID;

public record PaymentResponse(String receipt, UUID invoiceId, Instant expiresAt) {
}
