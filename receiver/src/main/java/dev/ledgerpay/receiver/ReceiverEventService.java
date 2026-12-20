package dev.ledgerpay.receiver;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class ReceiverEventService {

    private static final Logger log = LoggerFactory.getLogger(ReceiverEventService.class);

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final WebhookSignatureVerifier signatureVerifier;

    public ReceiverEventService(JdbcClient jdbc,
                                ObjectMapper objectMapper,
                                WebhookSignatureVerifier signatureVerifier) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.signatureVerifier = signatureVerifier;
    }

    /**
     * Runs in one database transaction. The method returns only after the transaction commits,
     * so the controller does not send 2xx before state and dedupe rows are durable.
     */
    @Transactional
    public WebhookAck receive(String signatureHeader, String rawBody) {
        signatureVerifier.verify(signatureHeader, rawBody);
        Event event = parseEnvelope(rawBody);

        int inserted = jdbc.sql("""
                        INSERT INTO processed_events (event_id, aggregate_id, event_sequence, type)
                        VALUES (?, ?, ?, ?)
                        ON CONFLICT (event_id) DO NOTHING
                        """)
                .params(event.eventId(), event.aggregateId(), event.sequence(), event.type())
                .update();
        if (inserted == 0) {
            log.info("Duplicate webhook event {}", event.eventId());
            return new WebhookAck("duplicate", event.eventId().toString());
        }

        int stateInserted = jdbc.sql("""
                        INSERT INTO aggregate_state
                            (aggregate_id, last_sequence, last_event_id, last_type, payload, updated_at)
                        VALUES (?, ?, ?, ?, ?::jsonb, now())
                        ON CONFLICT (aggregate_id) DO NOTHING
                        """)
                .params(event.aggregateId(), event.sequence(), event.eventId(),
                        event.type(), event.payloadJson())
                .update();
        if (stateInserted == 1) {
            log.info("Processed webhook event {} type={} aggregate={} sequence={}",
                    event.eventId(), event.type(), event.aggregateId(), event.sequence());
            return new WebhookAck("processed", event.eventId().toString());
        }

        long lastSequence = jdbc.sql("""
                        SELECT last_sequence
                        FROM aggregate_state
                        WHERE aggregate_id = ?
                        FOR UPDATE
                        """)
                .param(event.aggregateId())
                .query(Long.class)
                .single();
        if (event.sequence() <= lastSequence) {
            log.info("Ignoring stale webhook event {} type={} aggregate={} sequence={} (last={})",
                    event.eventId(), event.type(), event.aggregateId(), event.sequence(), lastSequence);
            return new WebhookAck("stale", event.eventId().toString());
        }

        jdbc.sql("""
                        UPDATE aggregate_state
                        SET last_sequence = ?,
                            last_event_id = ?,
                            last_type = ?,
                            payload = ?::jsonb,
                            updated_at = now()
                        WHERE aggregate_id = ?
                        """)
                .params(event.sequence(), event.eventId(), event.type(),
                        event.payloadJson(), event.aggregateId())
                .update();
        log.info("Processed webhook event {} type={} aggregate={} sequence={}",
                event.eventId(), event.type(), event.aggregateId(), event.sequence());
        return new WebhookAck("processed", event.eventId().toString());
    }

    private Event parseEnvelope(String rawBody) {
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            if (root == null || !root.isObject()) {
                throw invalidRequest("Event body must be a JSON object");
            }
            String rawEventId = requiredText(root, "event_id");
            String aggregateId = requiredText(root, "aggregate_id");
            String type = requiredText(root, "type");
            JsonNode sequenceNode = root.get("sequence");
            if (sequenceNode == null || !sequenceNode.canConvertToLong()
                    || sequenceNode.asLong() <= 0) {
                throw invalidRequest("sequence must be a positive integer");
            }
            JsonNode payloadNode = root.get("payload");
            if (payloadNode == null || payloadNode.isNull()) {
                throw invalidRequest("payload is required");
            }
            UUID eventId;
            try {
                eventId = UUID.fromString(rawEventId);
            } catch (IllegalArgumentException exception) {
                throw invalidRequest("event_id must be a UUID");
            }
            return new Event(eventId, sequenceNode.asLong(), type, aggregateId,
                    objectMapper.writeValueAsString(payloadNode));
        } catch (JsonProcessingException exception) {
            throw invalidRequest("Event body is not valid JSON");
        }
    }

    private static String requiredText(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw invalidRequest(field + " is required");
        }
        return node.asText();
    }

    private static ApiException invalidRequest(String message) {
        return new ApiException("invalid_request", HttpStatus.BAD_REQUEST, message);
    }

    public record WebhookAck(String status, String eventId) {
    }

    private record Event(
            UUID eventId,
            long sequence,
            String type,
            String aggregateId,
            String payloadJson) {
    }
}
