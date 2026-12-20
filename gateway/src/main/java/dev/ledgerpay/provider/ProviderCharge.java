package dev.ledgerpay.provider;

import java.time.Instant;
import java.util.UUID;

public record ProviderCharge(
        String providerChargeId,
        UUID topupId,
        long amountMinor,
        String currency,
        Instant createdAt,
        boolean succeeded) {
}
