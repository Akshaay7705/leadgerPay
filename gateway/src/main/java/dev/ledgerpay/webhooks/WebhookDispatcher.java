package dev.ledgerpay.webhooks;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.outbox.EventEnvelope;
import dev.ledgerpay.outbox.OutboxPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class WebhookDispatcher {

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);
    private static final int BATCH_LIMIT = 50;

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final HttpClient httpClient;
    private final boolean schedulingEnabled;
    private final int maxAttempts;
    private final long baseBackoffMs;
    private final long maxBackoffMs;
    private final long requestTimeoutMs;

    public WebhookDispatcher(JdbcClient jdbc,
                             ObjectMapper objectMapper,
                             PlatformTransactionManager transactionManager,
                             @Value("${ledgerpay.webhooks.scheduling-enabled:true}") boolean schedulingEnabled,
                             @Value("${ledgerpay.webhooks.max-attempts:5}") int maxAttempts,
                             @Value("${ledgerpay.webhooks.base-backoff-ms:500}") long baseBackoffMs,
                             @Value("${ledgerpay.webhooks.max-backoff-ms:30000}") long maxBackoffMs,
                             @Value("${ledgerpay.webhooks.request-timeout-ms:5000}") long requestTimeoutMs) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.schedulingEnabled = schedulingEnabled;
        this.maxAttempts = maxAttempts;
        this.baseBackoffMs = baseBackoffMs;
        this.maxBackoffMs = maxBackoffMs;
        this.requestTimeoutMs = requestTimeoutMs;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(requestTimeoutMs))
                .build();
    }

    /**
     * Idempotent Kafka consumer: a duplicate message for the same event_id only tries to insert
     * the same (event_id, endpoint_id) delivery rows, which the UNIQUE constraint ignores.
     */
    @KafkaListener(
            id = "webhookDispatcher",
            topics = OutboxPublisher.EVENTS_TOPIC,
            groupId = "${ledgerpay.webhooks.consumer-group:ledgerpay-webhook-dispatcher}")
    public void onEvent(String message) {
        EventEnvelope envelope;
        try {
            envelope = objectMapper.readValue(message, EventEnvelope.class);
        } catch (JsonProcessingException exception) {
            log.warn("Ignoring malformed event message: {}", exception.getMessage());
            return;
        }
        if (envelope.eventId() == null || envelope.type() == null
                || envelope.aggregateId() == null || envelope.sequence() <= 0) {
            log.warn("Ignoring event message with missing envelope fields");
            return;
        }

        List<UUID> endpointIds = jdbc.sql("SELECT id FROM webhook_endpoints ORDER BY created_at, id")
                .query(UUID.class)
                .list();
        for (UUID endpointId : endpointIds) {
            jdbc.sql("""
                            INSERT INTO webhook_deliveries
                                (id, event_id, event_sequence, event_type, aggregate_id,
                                 endpoint_id, event_json, status, attempts, next_attempt_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', 0, now())
                            ON CONFLICT (event_id, endpoint_id) DO NOTHING
                            """)
                    .params(UUID.randomUUID(), envelope.eventId(), envelope.sequence(),
                            envelope.type(), envelope.aggregateId(), endpointId, message)
                    .update();
        }
    }

    @Scheduled(fixedDelayString = "${ledgerpay.webhooks.dispatch-interval-ms:500}")
    public void scheduledDispatch() {
        if (!schedulingEnabled) {
            return;
        }
        try {
            dispatchDueDeliveries();
        } catch (RuntimeException exception) {
            log.warn("Webhook dispatch poll failed", exception);
        }
    }

    public int dispatchDueDeliveries() {
        List<UUID> due = jdbc.sql("""
                        SELECT id
                        FROM webhook_deliveries
                        WHERE status = 'PENDING' AND next_attempt_at <= now()
                        ORDER BY created_at, id
                        LIMIT ?
                        """)
                .param(BATCH_LIMIT)
                .query(UUID.class)
                .list();
        int attempted = 0;
        for (UUID deliveryId : due) {
            Boolean didAttempt = transactionTemplate.execute(status -> dispatchOne(deliveryId));
            if (Boolean.TRUE.equals(didAttempt)) {
                attempted++;
            }
        }
        return attempted;
    }

    private boolean dispatchOne(UUID deliveryId) {
        DeliveryRow row = jdbc.sql("""
                        SELECT d.id, d.attempts, d.event_json, e.url, e.secret
                        FROM webhook_deliveries d
                        JOIN webhook_endpoints e ON e.id = d.endpoint_id
                        WHERE d.id = ?
                          AND d.status = 'PENDING'
                          AND d.next_attempt_at <= now()
                        FOR UPDATE OF d SKIP LOCKED
                        """)
                .param(deliveryId)
                .query((rs, rowNum) -> new DeliveryRow(
                        rs.getObject("id", UUID.class),
                        rs.getInt("attempts"),
                        rs.getString("event_json"),
                        rs.getString("url"),
                        rs.getString("secret")))
                .optional()
                .orElse(null);
        if (row == null) {
            return false;
        }

        int attemptNumber = row.attempts() + 1;
        long timestampSeconds = Instant.now().getEpochSecond();
        String signature = WebhookSigner.signatureHeader(row.secret(), timestampSeconds, row.eventJson());
        HttpResult result = post(row.url(), row.eventJson(), signature);

        jdbc.sql("""
                        INSERT INTO webhook_delivery_attempts
                            (delivery_id, attempt_number, status_code, error, duration_ms, succeeded)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """)
                .params(row.id(), attemptNumber, result.statusCode(), result.error(),
                        result.durationMs(), result.succeeded())
                .update();

        if (result.succeeded()) {
            jdbc.sql("""
                            UPDATE webhook_deliveries
                            SET status = 'DELIVERED',
                                attempts = ?,
                                last_error = NULL,
                                updated_at = now()
                            WHERE id = ?
                            """)
                    .params(attemptNumber, row.id())
                    .update();
            log.info("Delivered event {} to endpoint {}", row.id(), row.url());
            return true;
        }

        if (attemptNumber >= maxAttempts) {
            jdbc.sql("""
                            UPDATE webhook_deliveries
                            SET status = 'DEAD',
                                attempts = ?,
                                last_error = ?,
                                updated_at = now()
                            WHERE id = ?
                            """)
                    .params(attemptNumber, result.error(), row.id())
                    .update();
            log.warn("Webhook delivery {} marked DEAD after {} attempts", row.id(), attemptNumber);
            return true;
        }

        long backoffMs = backoffMillis(attemptNumber);
        OffsetDateTime nextAttemptAt = OffsetDateTime.ofInstant(
                Instant.now().plusMillis(backoffMs), ZoneOffset.UTC);
        jdbc.sql("""
                        UPDATE webhook_deliveries
                        SET status = 'PENDING',
                            attempts = ?,
                            last_error = ?,
                            next_attempt_at = ?,
                            updated_at = now()
                        WHERE id = ?
                        """)
                .params(attemptNumber, result.error(), nextAttemptAt, row.id())
                .update();
        return true;
    }

    long backoffMillis(int failedAttempt) {
        return backoffMillis(failedAttempt, baseBackoffMs, maxBackoffMs);
    }

    static long backoffMillis(int failedAttempt, long baseBackoffMs, long maxBackoffMs) {
        long base = baseBackoffMs;
        for (int i = 0; i < failedAttempt - 1 && base < maxBackoffMs; i++) {
            base = Math.min(maxBackoffMs, base * 2);
        }
        base = Math.min(maxBackoffMs, base);
        long jitterBound = Math.max(0, base / 2);
        long jitter = jitterBound == 0 ? 0 : ThreadLocalRandom.current().nextLong(jitterBound + 1);
        return Math.min(maxBackoffMs, base + jitter);
    }

    private HttpResult post(String url, String body, String signature) {
        long started = System.nanoTime();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(requestTimeoutMs))
                    .header("Content-Type", "application/json")
                    .header("Ledgerpay-Signature", signature)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<Void> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.discarding());
            long durationMs = elapsedMillis(started);
            int statusCode = response.statusCode();
            if (statusCode >= 200 && statusCode < 300) {
                return new HttpResult(statusCode, null, durationMs, true);
            }
            return new HttpResult(statusCode, "HTTP " + statusCode, durationMs, false);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return new HttpResult(null, "interrupted", elapsedMillis(started), false);
        } catch (Exception exception) {
            String message = exception.getClass().getSimpleName()
                    + (exception.getMessage() == null ? "" : ": " + exception.getMessage());
            if (message.length() > 1000) {
                message = message.substring(0, 1000);
            }
            return new HttpResult(null, message, elapsedMillis(started), false);
        }
    }

    private static long elapsedMillis(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private record DeliveryRow(
            UUID id,
            int attempts,
            String eventJson,
            String url,
            String secret) {
    }

    private record HttpResult(
            Integer statusCode,
            String error,
            long durationMs,
            boolean succeeded) {
    }
}
