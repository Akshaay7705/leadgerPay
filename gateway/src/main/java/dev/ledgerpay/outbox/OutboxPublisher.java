package dev.ledgerpay.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

@Service
public class OutboxPublisher {

    public static final String EVENTS_TOPIC = "ledgerpay.events";

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final TransactionTemplate transactionTemplate;
    private final boolean pollingEnabled;
    private final int batchSize;
    private Consumer<Long> afterSendHook = outboxRowId -> {
    };

    public OutboxPublisher(JdbcClient jdbc,
                           ObjectMapper objectMapper,
                           KafkaTemplate<String, String> kafkaTemplate,
                           PlatformTransactionManager transactionManager,
                           @Value("${ledgerpay.outbox.polling-enabled:true}") boolean pollingEnabled,
                           @Value("${ledgerpay.outbox.batch-size:100}") int batchSize) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.kafkaTemplate = kafkaTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.pollingEnabled = pollingEnabled;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${ledgerpay.outbox.poll-interval-ms:1000}")
    public void pollAndPublish() {
        if (!pollingEnabled) {
            return;
        }
        try {
            publishPending();
        } catch (RuntimeException exception) {
            log.warn("Outbox publish poll failed", exception);
        }
    }

    public int publishPending() {
        Integer published = transactionTemplate.execute(status -> publishBatch());
        return published == null ? 0 : published;
    }

    void setAfterSendHook(Consumer<Long> hook) {
        this.afterSendHook = hook == null ? outboxRowId -> {
        } : hook;
    }

    private int publishBatch() {
        List<OutboxRow> rows = jdbc.sql("""
                        SELECT id, event_id, type, aggregate_id, payload::text AS payload, created_at
                        FROM outbox_events
                        WHERE published_at IS NULL
                        ORDER BY id
                        LIMIT ?
                        FOR UPDATE SKIP LOCKED
                        """)
                .param(batchSize)
                .query((rs, rowNum) -> mapRow(rs))
                .list();

        int count = 0;
        for (OutboxRow row : rows) {
            String message = envelopeJson(row);
            try {
                kafkaTemplate.send(EVENTS_TOPIC, row.aggregateId(), message)
                        .get(30, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while publishing outbox row " + row.id(),
                        exception);
            } catch (ExecutionException | TimeoutException exception) {
                throw new IllegalStateException("Kafka publish failed for outbox row " + row.id(),
                        exception);
            }

            // A crash after the broker ack but before this UPDATE rolls back the transaction,
            // leaving the row unpublished so it is sent again later (at-least-once).
            afterSendHook.accept(row.id());

            jdbc.sql("UPDATE outbox_events SET published_at = now() WHERE id = ?")
                    .param(row.id())
                    .update();
            count++;
        }
        return count;
    }

    private String envelopeJson(OutboxRow row) {
        try {
            JsonNode payload = objectMapper.readTree(row.payload());
            EventEnvelope envelope = new EventEnvelope(
                    row.id(),
                    row.eventId(),
                    row.type(),
                    row.aggregateId(),
                    payload,
                    row.createdAt());
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize outbox event " + row.eventId(),
                    exception);
        }
    }

    private static OutboxRow mapRow(ResultSet rs) throws SQLException {
        return new OutboxRow(
                rs.getLong("id"),
                rs.getObject("event_id", UUID.class),
                rs.getString("type"),
                rs.getString("aggregate_id"),
                rs.getString("payload"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private record OutboxRow(
            long id,
            UUID eventId,
            String type,
            String aggregateId,
            String payload,
            java.time.Instant createdAt) {
    }
}
