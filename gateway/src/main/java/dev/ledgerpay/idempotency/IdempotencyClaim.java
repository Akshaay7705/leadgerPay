package dev.ledgerpay.idempotency;

import java.util.UUID;

public record IdempotencyClaim(
        boolean replayed,
        UUID ownerToken,
        int responseStatus,
        String responseBody) {

    static IdempotencyClaim claimed(UUID ownerToken) {
        return new IdempotencyClaim(false, ownerToken, 0, null);
    }

    static IdempotencyClaim replayed(int responseStatus, String responseBody) {
        return new IdempotencyClaim(true, null, responseStatus, responseBody);
    }
}
