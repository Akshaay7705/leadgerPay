package dev.ledgerpay.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record WebhookDeliveryResponse(
        UUID deliveryId,
        UUID eventId,
        long eventSequence,
        String eventType,
        String aggregateId,
        UUID endpointId,
        String status,
        int attempts,
        String lastError,
        Instant createdAt,
        Instant updatedAt) {

    public record WebhookDeliveryList(List<WebhookDeliveryResponse> deliveries) {
    }
}
