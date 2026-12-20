package dev.ledgerpay.api;

import java.util.UUID;

public record TopupResponse(
        UUID topupId,
        UUID walletId,
        long amountMinor,
        String currency,
        String status,
        String providerChargeId) {
}
