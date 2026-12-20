package dev.ledgerpay.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.provider.FakePaymentProvider;
import dev.ledgerpay.support.PostgresIntegrationTest;
import dev.ledgerpay.support.StubHttpServer;
import dev.ledgerpay.webhooks.WebhookDispatcher;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OutboxPublisherTest extends PostgresIntegrationTest {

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

    @Value("${spring.kafka.bootstrap-servers}")
    String bootstrapServers;

    @BeforeEach
    void cleanState() {
        fakePaymentProvider.reset();
        outboxPublisher.setAfterSendHook(null);
        jdbc.sql("DELETE FROM webhook_delivery_attempts").update();
        jdbc.sql("DELETE FROM webhook_deliveries").update();
        jdbc.sql("DELETE FROM webhook_endpoints").update();
        jdbc.sql("DELETE FROM outbox_events").update();
    }

    @Test
    void crashBetweenKafkaSendAndPublishMarkCausesDuplicateMessageButNoDuplicateDelivery()
            throws Exception {
        try (StubHttpServer stub = new StubHttpServer()) {
            mockMvc.perform(post("/v1/webhook-endpoints")
                            .header("Idempotency-Key", "outbox-hook-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"url\":\"" + stub.url() + "\"}"))
                    .andExpect(status().isCreated());

            String walletId = createWallet();
            mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                            .header("Idempotency-Key", "outbox-topup-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"amount_minor\":500,\"currency\":\"USD\"}"))
                    .andExpect(status().isCreated());

            UUID eventId = jdbc.sql("""
                            SELECT event_id FROM outbox_events
                            WHERE aggregate_id = ? AND type = 'topup.completed'
                            """)
                    .param(walletId)
                    .query(UUID.class)
                    .single();

            outboxPublisher.setAfterSendHook(rowId -> {
                throw new IllegalStateException("simulated crash after Kafka ack");
            });
            assertThatThrownBy(() -> outboxPublisher.publishPending())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("simulated crash");
            assertThat(publishedAt(eventId)).isNull();

            outboxPublisher.setAfterSendHook(null);
            assertThat(outboxPublisher.publishPending()).isEqualTo(1);
            assertThat(publishedAt(eventId)).isNotNull();

            List<ConsumerRecord<String, String>> messages = readMessagesForEvent(eventId, 2);
            assertThat(messages).hasSize(2);
            assertThat(messages.get(0).value()).isEqualTo(messages.get(1).value());
            assertThat(messages.get(0).key()).isEqualTo(walletId);
            assertThat(messages.get(1).key()).isEqualTo(walletId);

            for (ConsumerRecord<String, String> message : messages) {
                webhookDispatcher.onEvent(message.value());
            }
            webhookDispatcher.dispatchDueDeliveries();

            assertThat(stub.awaitCount(1, Duration.ofSeconds(2))).isTrue();
            assertThat(stub.received()).hasSize(1);
            assertThat(jdbc.sql("SELECT count(*) FROM webhook_deliveries WHERE event_id = ?")
                    .param(eventId).query(Long.class).single()).isEqualTo(1);

            webhookDispatcher.onEvent(messages.get(0).value());
            webhookDispatcher.dispatchDueDeliveries();
            assertThat(stub.received()).hasSize(1);
        }
    }

    private String createWallet() throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/wallets")
                        .header("Idempotency-Key", "outbox-wallet-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"USD\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .get("wallet_id").asText();
    }

    private OffsetDateTime publishedAt(UUID eventId) {
        return jdbc.sql("SELECT published_at FROM outbox_events WHERE event_id = ?")
                .param(eventId)
                .query((rs, rowNum) -> rs.getObject("published_at", OffsetDateTime.class))
                .optional()
                .orElse(null);
    }

    private List<ConsumerRecord<String, String>> readMessagesForEvent(UUID eventId, int expected)
            throws Exception {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", bootstrapServers);
        properties.put("key.deserializer", StringDeserializer.class.getName());
        properties.put("value.deserializer", StringDeserializer.class.getName());
        properties.put("group.id", "test-outbox-reader-" + UUID.randomUUID());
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
        return matches;
    }
}
