package dev.ledgerpay.webhooks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.outbox.OutboxPublisher;
import dev.ledgerpay.provider.FakePaymentProvider;
import dev.ledgerpay.support.PostgresIntegrationTest;
import dev.ledgerpay.support.StubHttpServer;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WebhookDeliveryTest extends PostgresIntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    FakePaymentProvider fakePaymentProvider;

    @Autowired
    OutboxPublisher outboxPublisher;

    @Autowired
    WebhookDispatcher webhookDispatcher;

    @Autowired
    KafkaListenerEndpointRegistry listenerRegistry;

    @Value("${spring.kafka.bootstrap-servers}")
    String bootstrapServers;

    @BeforeEach
    void cleanWebhookTablesAndProvider() throws Exception {
        resetEventsTopic();
        fakePaymentProvider.reset();
        jdbc.sql("DELETE FROM webhook_delivery_attempts").update();
        jdbc.sql("DELETE FROM webhook_deliveries").update();
        jdbc.sql("DELETE FROM webhook_endpoints").update();
    }

    /**
     * The listener starts with auto.offset.reset=earliest. Recreating the topic before each test
     * keeps events published by other tests from being replayed and guarantees the listener sees
     * the event produced by the test even if it joins the topic after the event is produced.
     */
    private void resetEventsTopic() throws Exception {
        Properties properties = new Properties();
        properties.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        try (AdminClient admin = AdminClient.create(properties)) {
            try {
                admin.deleteTopics(List.of(OutboxPublisher.EVENTS_TOPIC))
                        .all().get(10, TimeUnit.SECONDS);
            } catch (ExecutionException ignored) {
                // Topic does not exist yet.
            }
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline
                    && admin.listTopics().names().get(10, TimeUnit.SECONDS)
                    .contains(OutboxPublisher.EVENTS_TOPIC)) {
                Thread.sleep(50);
            }
            try {
                admin.createTopics(List.of(new NewTopic(OutboxPublisher.EVENTS_TOPIC, 1, (short) 1)))
                        .all().get(10, TimeUnit.SECONDS);
            } catch (ExecutionException exception) {
                if (!(exception.getCause() instanceof TopicExistsException)) {
                    throw exception;
                }
            }
        }
    }

    @Test
    void dispatcherDeliversSignedWebhookAndDuplicateEventCreatesNoSecondEffect() throws Exception {
        try (StubHttpServer stub = new StubHttpServer()) {
            String secret = createEndpoint(stub.url());
            String walletId = createWallet("USD");
            UUID eventId = topupAndGetEventId(walletId, 500);
            outboxPublisher.publishPending();

            String message = readMessagesForEvent(eventId, 1).get(0).value();
            webhookDispatcher.onEvent(message);
            // Duplicate Kafka message must not create a second delivery.
            webhookDispatcher.onEvent(message);

            assertThat(webhookDispatcher.dispatchDueDeliveries()).isGreaterThanOrEqualTo(1);
            assertThat(stub.awaitCount(1, Duration.ofSeconds(2))).isTrue();
            assertThat(stub.received()).hasSize(1);

            StubHttpServer.ReceivedRequest received = stub.received().get(0);
            assertThat(received.contentType()).contains("application/json");
            assertThat(received.body()).isEqualTo(message);
            verifySignature(received.signature(), secret, received.body());

            assertThat(jdbc.sql("SELECT count(*) FROM webhook_deliveries WHERE event_id = ?")
                    .param(eventId).query(Long.class).single()).isEqualTo(1);
            assertThat(jdbc.sql("""
                            SELECT status || ':' || attempts
                            FROM webhook_deliveries
                            WHERE event_id = ?
                            """)
                    .param(eventId).query(String.class).single()).isEqualTo("DELIVERED:1");
            assertThat(jdbc.sql("""
                            SELECT count(*)
                            FROM webhook_delivery_attempts a
                            JOIN webhook_deliveries d ON d.id = a.delivery_id
                            WHERE d.event_id = ? AND a.succeeded AND a.status_code = 200
                            """)
                    .param(eventId).query(Long.class).single()).isEqualTo(1);

            // Re-running both consumer and dispatcher causes no extra HTTP request.
            webhookDispatcher.onEvent(message);
            webhookDispatcher.dispatchDueDeliveries();
            assertThat(stub.received()).hasSize(1);
        }
    }

    @Test
    void failedDeliveryRetriesThenBecomesDeadAndIsListed() throws Exception {
        try (StubHttpServer stub = new StubHttpServer().respondWith(500)) {
            createEndpoint(stub.url());
            String walletId = createWallet("USD");
            UUID eventId = topupAndGetEventId(walletId, 600);
            outboxPublisher.publishPending();

            String message = readMessagesForEvent(eventId, 1).get(0).value();
            webhookDispatcher.onEvent(message);

            assertThat(webhookDispatcher.dispatchDueDeliveries()).isGreaterThanOrEqualTo(1);
            assertDeliveryStatus(eventId, "PENDING", 1, 1);
            forceDue(eventId);

            webhookDispatcher.dispatchDueDeliveries();
            assertDeliveryStatus(eventId, "PENDING", 2, 2);
            forceDue(eventId);

            webhookDispatcher.dispatchDueDeliveries();
            assertDeliveryStatus(eventId, "DEAD", 3, 3);
            assertThat(stub.received()).hasSize(3);

            String deliveryId = jdbc.sql(
                            "SELECT id::text FROM webhook_deliveries WHERE event_id = ?")
                    .param(eventId).query(String.class).single();
            mockMvc.perform(get("/v1/webhook-deliveries").param("status", "DEAD"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.deliveries.length()").value(1))
                    .andExpect(jsonPath("$.deliveries[0].delivery_id").value(deliveryId))
                    .andExpect(jsonPath("$.deliveries[0].status").value("DEAD"))
                    .andExpect(jsonPath("$.deliveries[0].attempts").value(3))
                    .andExpect(jsonPath("$.deliveries[0].event_type").value("topup.completed"));
            mockMvc.perform(get("/v1/webhook-deliveries").param("status", "PENDING"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.deliveries.length()").value(0));
            mockMvc.perform(get("/v1/webhook-deliveries").param("status", "NOPE"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("invalid_request"));

            // DEAD deliveries are terminal and are not attempted again.
            webhookDispatcher.dispatchDueDeliveries();
            assertThat(stub.received()).hasSize(3);
            assertThat(jdbc.sql("""
                            SELECT count(*)
                            FROM webhook_delivery_attempts a
                            JOIN webhook_deliveries d ON d.id = a.delivery_id
                            WHERE d.event_id = ?
                            """)
                    .param(eventId).query(Long.class).single()).isEqualTo(3);
        }
    }

    @Test
    void eventFlowsThroughKafkaListenerToWebhookEndpoint() throws Exception {
        try (StubHttpServer stub = new StubHttpServer()) {
            String secret = createEndpoint(stub.url());
            String walletId = createWallet("USD");
            UUID eventId = topupAndGetEventId(walletId, 900);

            MessageListenerContainer container = listenerRegistry.getListenerContainer("webhookDispatcher");
            assertThat(container).isNotNull();
            container.start();
            try {
                long deadline = System.currentTimeMillis() + 10_000;
                while (System.currentTimeMillis() < deadline
                        && container.getAssignedPartitions().isEmpty()) {
                    Thread.sleep(50);
                }
                assertThat(container.getAssignedPartitions()).isNotEmpty();

                outboxPublisher.publishPending();
                long deliveryDeadline = System.currentTimeMillis() + 10_000;
                while (System.currentTimeMillis() < deliveryDeadline && stub.received().isEmpty()) {
                    webhookDispatcher.dispatchDueDeliveries();
                    Thread.sleep(50);
                }
                assertThat(stub.received()).hasSize(1);

                StubHttpServer.ReceivedRequest received = stub.received().get(0);
                JsonNode envelope = objectMapper.readTree(received.body());
                assertThat(envelope.get("event_id").asText()).isEqualTo(eventId.toString());
                assertThat(envelope.get("type").asText()).isEqualTo("topup.completed");
                assertThat(envelope.get("aggregate_id").asText()).isEqualTo(walletId);
                assertThat(envelope.get("payload").get("amount_minor").asLong()).isEqualTo(900);
                verifySignature(received.signature(), secret, received.body());

                mockMvc.perform(get("/v1/webhook-deliveries").param("status", "DELIVERED"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.deliveries.length()").value(1))
                        .andExpect(jsonPath("$.deliveries[0].event_id").value(eventId.toString()))
                        .andExpect(jsonPath("$.deliveries[0].status").value("DELIVERED"));
            } finally {
                container.stop();
            }
        }
    }

    private String createEndpoint(String url) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/webhook-endpoints")
                        .header("Idempotency-Key", "hook-test-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("secret").asText();
    }

    private String createWallet(String currency) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/wallets")
                        .header("Idempotency-Key", "hook-wallet-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"" + currency + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .get("wallet_id").asText();
    }

    private UUID topupAndGetEventId(String walletId, long amountMinor) throws Exception {
        mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .header("Idempotency-Key", "hook-topup-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":" + amountMinor + ",\"currency\":\"USD\"}"))
                .andExpect(status().isCreated());
        return jdbc.sql("""
                        SELECT event_id
                        FROM outbox_events
                        WHERE aggregate_id = ? AND type = 'topup.completed'
                        ORDER BY id DESC LIMIT 1
                        """)
                .param(walletId)
                .query(UUID.class)
                .single();
    }

    private List<ConsumerRecord<String, String>> readMessagesForEvent(UUID eventId, int expected)
            throws Exception {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", bootstrapServers);
        properties.put("key.deserializer", StringDeserializer.class.getName());
        properties.put("value.deserializer", StringDeserializer.class.getName());
        properties.put("group.id", "test-kafka-reader-" + UUID.randomUUID());
        properties.put("auto.offset.reset", "earliest");
        properties.put("enable.auto.commit", "false");

        List<ConsumerRecord<String, String>> matches = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 10_000;
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
            consumer.subscribe(List.of(OutboxPublisher.EVENTS_TOPIC));
            while (System.currentTimeMillis() < deadline && matches.size() < expected) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(200));
                for (ConsumerRecord<String, String> record : records) {
                    if (record.value() != null
                            && record.value().contains("\"event_id\":\"" + eventId + "\"")) {
                        matches.add(record);
                    }
                }
            }
        }
        assertThat(matches).hasSize(expected);
        return matches;
    }

    private void setDeliveryAttempts(UUID eventId, String status, int attempts, int attemptRows) {
        assertThat(jdbc.sql("""
                        SELECT status || ':' || attempts
                        FROM webhook_deliveries
                        WHERE event_id = ?
                        """)
                .param(eventId).query(String.class).single())
                .isEqualTo(status + ":" + attempts);
        assertThat(jdbc.sql("""
                        SELECT count(*)
                        FROM webhook_delivery_attempts a
                        JOIN webhook_deliveries d ON d.id = a.delivery_id
                        WHERE d.event_id = ?
                        """)
                .param(eventId).query(Long.class).single())
                .isEqualTo((long) attemptRows);
    }

    private void assertDeliveryStatus(UUID eventId, String status, int attempts, int attemptRows) {
        setDeliveryAttempts(eventId, status, attempts, attemptRows);
        if ("PENDING".equals(status)) {
            assertThat(jdbc.sql("""
                            SELECT next_attempt_at
                            FROM webhook_deliveries
                            WHERE event_id = ?
                            """)
                    .param(eventId).query(java.time.OffsetDateTime.class).single())
                    .isAfter(java.time.OffsetDateTime.now().minusSeconds(1));
        }
        assertThat(jdbc.sql("SELECT last_error FROM webhook_deliveries WHERE event_id = ?")
                .param(eventId).query(String.class).single()).contains("HTTP 500");
    }

    private void forceDue(UUID eventId) {
        jdbc.sql("UPDATE webhook_deliveries SET next_attempt_at = now() - interval '1 second' WHERE event_id = ?")
                .param(eventId)
                .update();
    }

    private static void verifySignature(String header, String secret, String body) throws Exception {
        assertThat(header).isNotNull();
        String timestampPart = null;
        String signaturePart = null;
        for (String part : header.split(",")) {
            if (part.startsWith("t=")) {
                timestampPart = part.substring(2);
            } else if (part.startsWith("v1=")) {
                signaturePart = part.substring(3);
            }
        }
        assertThat(timestampPart).isNotNull();
        assertThat(signaturePart).isNotNull();
        long timestamp = Long.parseLong(timestampPart);
        assertThat(Math.abs(Instant.now().getEpochSecond() - timestamp)).isLessThanOrEqualTo(300);

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = HexFormat.of().formatHex(
                mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        assertThat(signaturePart).isEqualTo(expected);
    }
}
