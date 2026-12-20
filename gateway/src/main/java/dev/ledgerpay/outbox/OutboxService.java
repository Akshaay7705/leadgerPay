package dev.ledgerpay.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class OutboxService {

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;

    public OutboxService(JdbcClient jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    /**
     * Must be called inside the same database transaction as the ledger or state change it
     * describes. The MANDATORY propagation makes a missing transaction fail immediately.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID enqueue(String type, String aggregateId, Object payload) {
        UUID eventId = UUID.randomUUID();
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize outbox event payload", exception);
        }
        jdbc.sql("""
                        INSERT INTO outbox_events (event_id, type, aggregate_id, payload)
                        VALUES (?, ?, ?, ?::jsonb)
                        """)
                .params(eventId, type, aggregateId, payloadJson)
                .update();
        return eventId;
    }
}
