package dev.ledgerpay.receiver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "receiver.webhook-secret=test-webhook-secret"
})
@AutoConfigureMockMvc
class ReceiverWebhookTest {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    static final String SECRET = "test-webhook-secret";

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcClient jdbc;

    @Test
    void validEventIsProcessedAndDuplicateDeliveryIsProcessedOnce() throws Exception {
        String aggregateId = "wallet-" + UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String body = envelope(eventId, 1, "topup.completed", aggregateId, 500);
        String signature = signatureHeader(SECRET, Instant.now().getEpochSecond(), body);

        mockMvc.perform(post("/hooks")
                        .header("Ledgerpay-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"))
                .andExpect(jsonPath("$.event_id").value(eventId.toString()));

        assertThat(processedCount(eventId)).isEqualTo(1);
        assertThat(lastSequence(aggregateId)).isEqualTo(1);
        String originalUpdatedAt = stateUpdatedAt(aggregateId);

        mockMvc.perform(post("/hooks")
                        .header("Ledgerpay-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("duplicate"));

        assertThat(processedCount(eventId)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM processed_events WHERE aggregate_id = ?")
                .param(aggregateId).query(Long.class).single()).isEqualTo(1);
        assertThat(lastSequence(aggregateId)).isEqualTo(1);
        assertThat(stateUpdatedAt(aggregateId)).isEqualTo(originalUpdatedAt);
    }

    @Test
    void tamperedBodyAndWrongSignatureAreRejected() throws Exception {
        String aggregateId = "wallet-" + UUID.randomUUID();
        String original = envelope(UUID.randomUUID(), 1, "topup.completed", aggregateId, 500);
        String tampered = original.replace("500", "501");
        String signature = signatureHeader(SECRET, Instant.now().getEpochSecond(), original);

        mockMvc.perform(post("/hooks")
                        .header("Ledgerpay-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tampered))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_signature"));

        String wrongSecretSignature = signatureHeader(
                "wrong-secret", Instant.now().getEpochSecond(), original);
        mockMvc.perform(post("/hooks")
                        .header("Ledgerpay-Signature", wrongSecretSignature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(original))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_signature"));

        assertThat(jdbc.sql("SELECT count(*) FROM aggregate_state WHERE aggregate_id = ?")
                .param(aggregateId).query(Long.class).single()).isZero();
    }

    @Test
    void oldTimestampIsRejected() throws Exception {
        String aggregateId = "wallet-" + UUID.randomUUID();
        String body = envelope(UUID.randomUUID(), 1, "payment.succeeded", aggregateId, 200);
        long oldTimestamp = Instant.now().minusSeconds(301).getEpochSecond();

        mockMvc.perform(post("/hooks")
                        .header("Ledgerpay-Signature", signatureHeader(SECRET, oldTimestamp, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_signature"));

        mockMvc.perform(post("/hooks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_signature"));

        assertThat(jdbc.sql("SELECT count(*) FROM aggregate_state WHERE aggregate_id = ?")
                .param(aggregateId).query(Long.class).single()).isZero();
    }

    @Test
    void outOfOrderEventDoesNotRegressState() throws Exception {
        String aggregateId = "wallet-" + UUID.randomUUID();
        UUID newerEventId = UUID.randomUUID();
        String newer = envelope(newerEventId, 2, "topup.completed", aggregateId, 700);

        postSigned(newer)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));
        assertThat(lastSequence(aggregateId)).isEqualTo(2);

        UUID olderEventId = UUID.randomUUID();
        String older = envelope(olderEventId, 1, "topup.completed", aggregateId, 500);
        postSigned(older)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("stale"));

        assertThat(processedCount(olderEventId)).isEqualTo(1);
        assertThat(lastSequence(aggregateId)).isEqualTo(2);
        assertThat(jdbc.sql("""
                        SELECT last_event_id::text
                        FROM aggregate_state
                        WHERE aggregate_id = ?
                        """)
                .param(aggregateId).query(String.class).single()).isEqualTo(newerEventId.toString());
        assertThat(jdbc.sql("""
                        SELECT payload->>'amount_minor'
                        FROM aggregate_state
                        WHERE aggregate_id = ?
                        """)
                .param(aggregateId).query(String.class).single()).isEqualTo("700");

        UUID newestEventId = UUID.randomUUID();
        String newest = envelope(newestEventId, 3, "payment.succeeded", aggregateId, 200);
        postSigned(newest)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));
        assertThat(lastSequence(aggregateId)).isEqualTo(3);
        assertThat(jdbc.sql("""
                        SELECT last_event_id::text
                        FROM aggregate_state
                        WHERE aggregate_id = ?
                        """)
                .param(aggregateId).query(String.class).single()).isEqualTo(newestEventId.toString());
    }

    private org.springframework.test.web.servlet.ResultActions postSigned(String body) throws Exception {
        String signature = signatureHeader(SECRET, Instant.now().getEpochSecond(), body);
        return mockMvc.perform(post("/hooks")
                .header("Ledgerpay-Signature", signature)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String envelope(UUID eventId, long sequence, String type,
                            String aggregateId, long amountMinor) {
        return "{\"sequence\":" + sequence
                + ",\"event_id\":\"" + eventId + "\""
                + ",\"type\":\"" + type + "\""
                + ",\"aggregate_id\":\"" + aggregateId + "\""
                + ",\"payload\":{\"aggregate_id\":\"" + aggregateId
                + "\",\"amount_minor\":" + amountMinor + "}"
                + ",\"created_at\":\"" + Instant.now() + "\"}";
    }

    private static String signatureHeader(String secret, long timestampSeconds, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal((timestampSeconds + "." + body)
                    .getBytes(StandardCharsets.UTF_8));
            return "t=" + timestampSeconds + ",v1=" + HexFormat.of().formatHex(digest);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private long processedCount(UUID eventId) {
        return jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id = ?")
                .param(eventId).query(Long.class).single();
    }

    private long lastSequence(String aggregateId) {
        return jdbc.sql("SELECT last_sequence FROM aggregate_state WHERE aggregate_id = ?")
                .param(aggregateId).query(Long.class).single();
    }

    private String stateUpdatedAt(String aggregateId) {
        return jdbc.sql("SELECT updated_at::text FROM aggregate_state WHERE aggregate_id = ?")
                .param(aggregateId).query(String.class).single();
    }
}
