package dev.ledgerpay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.provider.FakePaymentProvider;
import dev.ledgerpay.provider.FakePaymentProvider.FailureMode;
import dev.ledgerpay.provider.ProviderCharge;
import dev.ledgerpay.payments.TopupService;
import dev.ledgerpay.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EventsTest extends PostgresIntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    FakePaymentProvider fakePaymentProvider;

    @Autowired
    TopupService topupService;

    @BeforeEach
    void resetProvider() {
        fakePaymentProvider.reset();
    }

    @Test
    void completedTopupEnqueuesOneOutboxEventAndReplayDoesNotDuplicateIt() throws Exception {
        String walletId = createWallet("USD");
        String key = "events-topup-" + UUID.randomUUID();
        String body = "{\"amount_minor\":500,\"currency\":\"USD\"}";

        MvcResult first = postTopup(walletId, key, body);
        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        String topupId = json(first).get("topup_id").asText();
        String providerChargeId = json(first).get("provider_charge_id").asText();

        JsonNode event = singleOutboxEvent(walletId, "topup.completed");
        assertThat(event.get("aggregate_id").asText()).isEqualTo(walletId);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_id = ? AND published_at IS NULL")
                .param(UUID.fromString(event.get("event_id").asText()))
                .query(Long.class)
                .single()).isEqualTo(1);
        JsonNode payload = event.get("payload");
        assertThat(payload.get("topup_id").asText()).isEqualTo(topupId);
        assertThat(payload.get("wallet_id").asText()).isEqualTo(walletId);
        assertThat(payload.get("amount_minor").asLong()).isEqualTo(500);
        assertThat(payload.get("currency").asText()).isEqualTo("USD");
        assertThat(payload.get("provider_charge_id").asText()).isEqualTo(providerChargeId);

        MvcResult replay = postTopup(walletId, key, body);
        assertThat(replay.getResponse().getStatus()).isEqualTo(201);
        assertThat(outboxEventCount(walletId, "topup.completed")).isEqualTo(1);
    }

    @Test
    void declinedAndTimedOutTopupsEnqueueFailedEventsAndRecoveryEnqueuesCompleted() throws Exception {
        String walletId = createWallet("USD");
        fakePaymentProvider.failNextCharge(FailureMode.DECLINE);

        MvcResult declined = postTopup(walletId, "events-decline-" + UUID.randomUUID(),
                "{\"amount_minor\":500,\"currency\":\"USD\"}");
        assertThat(declined.getResponse().getStatus()).isEqualTo(402);
        String declinedTopupId = latestTopupId(walletId);

        JsonNode failedEvent = singleOutboxEvent(walletId, "topup.failed");
        assertThat(failedEvent.get("payload").get("topup_id").asText()).isEqualTo(declinedTopupId);
        assertThat(failedEvent.get("payload").get("failure_code").asText()).isEqualTo("card_declined");

        fakePaymentProvider.failNextCharge(FailureMode.TIMEOUT_AFTER_SUCCESS);
        MvcResult timedOut = postTopup(walletId, "events-timeout-" + UUID.randomUUID(),
                "{\"amount_minor\":700,\"currency\":\"USD\"}");
        assertThat(timedOut.getResponse().getStatus()).isEqualTo(504);
        String timedOutTopupId = latestTopupId(walletId);
        assertThat(outboxEventCount(walletId, "topup.failed")).isEqualTo(2);

        List<ProviderCharge> charges = fakePaymentProvider.listCharges(
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(60));
        ProviderCharge charge = charges.stream()
                .filter(candidate -> candidate.topupId().toString().equals(timedOutTopupId))
                .findFirst()
                .orElseThrow();
        topupService.recoverCharge(charge);

        assertThat(outboxEventCount(walletId, "topup.completed")).isEqualTo(1);
        String completedJson = jdbc.sql("""
                        SELECT payload::text
                        FROM outbox_events
                        WHERE aggregate_id = ? AND type = 'topup.completed'
                        ORDER BY id DESC LIMIT 1
                        """)
                .param(walletId)
                .query(String.class)
                .single();
        JsonNode payload = objectMapper.readTree(completedJson);
        assertThat(payload.get("topup_id").asText()).isEqualTo(timedOutTopupId);
        assertThat(payload.get("amount_minor").asLong()).isEqualTo(700);

        topupService.recoverCharge(charge);
        assertThat(outboxEventCount(walletId, "topup.completed")).isEqualTo(1);
    }

    @Test
    void paymentSucceededIsEmittedOnceAndFailedPaymentEmitsNothing() throws Exception {
        String walletId = createWallet("USD");
        assertThat(postTopup(walletId, "events-fund-" + UUID.randomUUID(),
                "{\"amount_minor\":500,\"currency\":\"USD\"}").getResponse().getStatus())
                .isEqualTo(201);

        String invoiceId = requestInvoice();
        MvcResult paid = postJson("/v1/payments", "events-pay-" + UUID.randomUUID(),
                "{\"invoice_id\":\"" + invoiceId + "\",\"wallet_id\":\"" + walletId + "\"}");
        assertThat(paid.getResponse().getStatus()).isEqualTo(201);

        JsonNode event = singleOutboxEvent(walletId, "payment.succeeded");
        assertThat(event.get("aggregate_id").asText()).isEqualTo(walletId);
        assertThat(event.get("payload").get("invoice_id").asText()).isEqualTo(invoiceId);
        assertThat(event.get("payload").get("wallet_id").asText()).isEqualTo(walletId);
        assertThat(event.get("payload").get("resource_id").asText()).isEqualTo("report");
        assertThat(event.get("payload").get("amount_minor").asLong()).isEqualTo(200);
        assertThat(event.get("payload").get("currency").asText()).isEqualTo("USD");

        // Paying the same invoice again returns the receipt but is not a new ledger change or event.
        MvcResult replay = postJson("/v1/payments", "events-pay-again-" + UUID.randomUUID(),
                "{\"invoice_id\":\"" + invoiceId + "\",\"wallet_id\":\"" + walletId + "\"}");
        assertThat(replay.getResponse().getStatus()).isEqualTo(200);
        assertThat(outboxEventCount(walletId, "payment.succeeded")).isEqualTo(1);

        String emptyWallet = createWallet("USD");
        String otherInvoice = requestInvoice();
        MvcResult insufficient = postJson("/v1/payments", "events-pay-nsf-" + UUID.randomUUID(),
                "{\"invoice_id\":\"" + otherInvoice + "\",\"wallet_id\":\"" + emptyWallet + "\"}");
        assertThat(insufficient.getResponse().getStatus()).isEqualTo(409);
        assertThat(outboxEventCount(emptyWallet, "payment.succeeded")).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_transactions WHERE business_key = ?")
                .param("payment:" + otherInvoice).query(Long.class).single()).isZero();
    }

    private String createWallet(String currency) throws Exception {
        MvcResult result = postJson("/v1/wallets", "events-wallet-" + UUID.randomUUID(),
                "{\"currency\":\"" + currency + "\"}");
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        return json(result).get("wallet_id").asText();
    }

    private MvcResult postTopup(String walletId, String key, String body) throws Exception {
        return mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private String requestInvoice() throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/resources/report"))
                .andExpect(status().isPaymentRequired())
                .andReturn();
        return json(result).get("invoice_id").asText();
    }

    private MvcResult postJson(String path, String key, String body) throws Exception {
        return mockMvc.perform(post(path)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode singleOutboxEvent(String aggregateId, String type) {
        List<JsonNode> rows = jdbc.sql("""
                        SELECT event_id, type, aggregate_id, payload::text AS payload
                        FROM outbox_events
                        WHERE aggregate_id = ? AND type = ?
                        ORDER BY id DESC LIMIT 1
                        """)
                .params(aggregateId, type)
                .query((rs, rowNum) -> {
                    com.fasterxml.jackson.databind.node.ObjectNode node =
                            objectMapper.createObjectNode();
                    node.put("event_id", rs.getString("event_id"));
                    node.put("type", rs.getString("type"));
                    node.put("aggregate_id", rs.getString("aggregate_id"));
                    try {
                        node.set("payload", objectMapper.readTree(rs.getString("payload")));
                    } catch (Exception exception) {
                        throw new IllegalStateException(exception);
                    }
                    return (JsonNode) node;
                })
                .list();
        if (rows.isEmpty()) {
            throw new AssertionError("Expected outbox event " + type + " for " + aggregateId);
        }
        return rows.get(0);
    }

    private long outboxEventCount(String aggregateId, String type) {
        return jdbc.sql("""
                        SELECT count(*)
                        FROM outbox_events
                        WHERE aggregate_id = ? AND type = ?
                        """)
                .params(aggregateId, type)
                .query(Long.class)
                .single();
    }

    private String latestTopupId(String walletId) {
        return jdbc.sql("""
                        SELECT id::text
                        FROM topups
                        WHERE wallet_id = ?
                        ORDER BY created_at DESC, id DESC
                        LIMIT 1
                        """)
                .param(UUID.fromString(walletId))
                .query(String.class)
                .single();
    }
}
