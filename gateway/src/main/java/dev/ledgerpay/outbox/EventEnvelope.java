package dev.ledgerpay.outbox;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

public record EventEnvelope(
        long sequence,
        UUID eventId,
        String type,
        String aggregateId,
        JsonNode payload,
        Instant createdAt) {
}
