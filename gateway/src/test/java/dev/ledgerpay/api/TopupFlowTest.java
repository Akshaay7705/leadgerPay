package dev.ledgerpay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.payments.TopupService;
import dev.ledgerpay.provider.FakePaymentProvider;
import dev.ledgerpay.provider.FakePaymentProvider.FailureMode;
import dev.ledgerpay.provider.ProviderCharge;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TopupFlowTest extends PostgresIntegrationTest {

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
    void resetFakeProvider() {
        fakePaymentProvider.reset();
    }

    @Test
    void successfulTopupCreditsWalletAndReplaysIdempotently() throws Exception {
        String walletId = createWallet("USD");
        String key = "topup-" + UUID.randomUUID();
        String body = "{\"amount_minor\":500,\"currency\":\"USD\"}";

        MvcResult first = postTopup(walletId, key, body);
        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        String firstBody = first.getResponse().getContentAsString();
        JsonNode response = json(first);
        UUID topupId = UUID.fromString(response.get("topup_id").asText());
        String providerChargeId = response.get("provider_charge_id").asText();

        assertThat(response.get("wallet_id").asText()).isEqualTo(walletId);
        assertThat(response.get("amount_minor").asLong()).isEqualTo(500);
        assertThat(response.get("currency").asText()).isEqualTo("USD");
        assertThat(response.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(providerChargeId).isNotBlank();

        mockMvc.perform(get("/v1/wallets/" + walletId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance_minor").value(500))
                .andExpect(jsonPath("$.derived_balance_minor").value(500));

        assertThat(topupStatus(topupId)).isEqualTo("COMPLETED");
        assertThat(topupProviderChargeId(topupId)).isEqualTo(providerChargeId);
        assertThat(topupCount(UUID.fromString(walletId))).isEqualTo(1);
        assertTopupLedgerEntries(providerChargeId, walletId, 500);

        MvcResult replay = postTopup(walletId, key, body);
        assertThat(replay.getResponse().getStatus()).isEqualTo(201);
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(firstBody);
        assertThat(topupCount(UUID.fromString(walletId))).isEqualTo(1);
        assertThat(ledgerTransactionCount("topup:" + providerChargeId)).isEqualTo(1);
        assertBalance(walletId, 500);

        mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":600,\"currency\":\"USD\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("idempotency_key_conflict"));
        assertThat(topupCount(UUID.fromString(walletId))).isEqualTo(1);
        assertBalance(walletId, 500);
    }

    @Test
    void declinedTopupMarksFailedAndDoesNotCredit() throws Exception {
        String walletId = createWallet("USD");
        String key = "topup-decline-" + UUID.randomUUID();
        String body = "{\"amount_minor\":500,\"currency\":\"USD\"}";
        fakePaymentProvider.failNextCharge(FailureMode.DECLINE);

        mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error.code").value("topup_declined"));

        UUID topupId = latestTopupId(walletId);
        assertThat(topupStatus(topupId)).isEqualTo("FAILED");
        assertThat(topupProviderChargeId(topupId)).isNull();
        assertThat(ledgerEntryCountForWallet(walletId)).isZero();
        assertBalance(walletId, 0);
        assertThat(fakePaymentProvider.listCharges(
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(60))).isEmpty();

        // The idempotency key is released after a failed top-up, so a retry can succeed.
        MvcResult retry = postTopup(walletId, key, body);
        assertThat(retry.getResponse().getStatus()).isEqualTo(201);
        assertBalance(walletId, 500);
        assertThat(topupCount(UUID.fromString(walletId))).isEqualTo(2);
    }

    @Test
    void timeoutAfterSuccessIsRecoverableAndNeverDoubled() throws Exception {
        String walletId = createWallet("USD");
        String key = "topup-timeout-" + UUID.randomUUID();
        String body = "{\"amount_minor\":500,\"currency\":\"USD\"}";
        fakePaymentProvider.failNextCharge(FailureMode.TIMEOUT_AFTER_SUCCESS);

        mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.error.code").value("provider_timeout"));

        UUID topupId = latestTopupId(walletId);
        assertThat(topupStatus(topupId)).isEqualTo("FAILED");
        assertThat(topupProviderChargeId(topupId)).isNull();
        assertThat(ledgerEntryCountForWallet(walletId)).isZero();
        assertBalance(walletId, 0);

        List<ProviderCharge> charges = fakePaymentProvider.listCharges(
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(60));
        assertThat(charges).hasSize(1);
        ProviderCharge charge = charges.get(0);
        assertThat(charge.topupId()).isEqualTo(topupId);
        assertThat(charge.amountMinor()).isEqualTo(500);
        assertThat(charge.currency()).isEqualTo("USD");
        assertThat(charge.succeeded()).isTrue();

        topupService.recoverCharge(charge);

        assertThat(topupStatus(topupId)).isEqualTo("COMPLETED");
        assertThat(topupProviderChargeId(topupId)).isEqualTo(charge.providerChargeId());
        assertThat(topupCount(UUID.fromString(walletId))).isEqualTo(1);
        assertThat(ledgerTransactionCount("topup:" + charge.providerChargeId())).isEqualTo(1);
        assertTopupLedgerEntries(charge.providerChargeId(), walletId, 500);
        assertBalance(walletId, 500);

        // Repeated recovery must not create another ledger transaction or another credit.
        topupService.recoverCharge(charge);
        topupService.recoverCharge(charge);

        assertThat(ledgerTransactionCount("topup:" + charge.providerChargeId())).isEqualTo(1);
        assertThat(ledgerEntryCountForWallet(walletId)).isEqualTo(1);
        assertBalance(walletId, 500);
    }

    @Test
    void topupErrorsForUnknownWalletMissingKeyAndMismatchedCurrency() throws Exception {
        String walletId = createWallet("USD");
        String body = "{\"amount_minor\":500,\"currency\":\"USD\"}";

        mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("idempotency_key_required"));

        mockMvc.perform(post("/v1/wallets/" + UUID.randomUUID() + "/topups")
                        .header("Idempotency-Key", "topup-unknown-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("wallet_not_found"));

        mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .header("Idempotency-Key", "topup-eur-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":500,\"currency\":\"EUR\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("currency_mismatch"));

        mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .header("Idempotency-Key", "topup-bad-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":0,\"currency\":\"USD\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"));
    }

    private String createWallet(String currency) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/wallets")
                        .header("Idempotency-Key", "wallet-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"" + currency + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return json(result).get("wallet_id").asText();
    }

    private MvcResult postTopup(String walletId, String key, String body) throws Exception {
        return mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private String topupStatus(UUID topupId) {
        return jdbc.sql("SELECT status FROM topups WHERE id = ?")
                .param(topupId)
                .query(String.class)
                .single();
    }

    private String topupProviderChargeId(UUID topupId) {
        return jdbc.sql("SELECT provider_charge_id FROM topups WHERE id = ?")
                .param(topupId)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    private UUID latestTopupId(String walletId) {
        return jdbc.sql("SELECT id FROM topups WHERE wallet_id = ? ORDER BY created_at DESC LIMIT 1")
                .param(UUID.fromString(walletId))
                .query(UUID.class)
                .single();
    }

    private long topupCount(UUID walletId) {
        return jdbc.sql("SELECT count(*) FROM topups WHERE wallet_id = ?")
                .param(walletId)
                .query(Long.class)
                .single();
    }

    private long ledgerTransactionCount(String businessKey) {
        return jdbc.sql("SELECT count(*) FROM ledger_transactions WHERE business_key = ?")
                .param(businessKey)
                .query(Long.class)
                .single();
    }

    private long ledgerEntryCountForWallet(String walletId) {
        return jdbc.sql("""
                        SELECT count(*)
                        FROM ledger_entries e
                        JOIN wallets w ON w.account_id = e.account_id
                        WHERE w.id = ?
                        """)
                .param(UUID.fromString(walletId))
                .query(Long.class)
                .single();
    }

    private void assertTopupLedgerEntries(String providerChargeId, String walletId, long amount) {
        long transactionId = jdbc.sql("SELECT id FROM ledger_transactions WHERE business_key = ?")
                .param("topup:" + providerChargeId)
                .query(Long.class)
                .single();
        long matchingEntries = jdbc.sql("""
                        SELECT count(*)
                        FROM ledger_entries e
                        JOIN accounts a ON a.id = e.account_id
                        WHERE e.transaction_id = ?
                          AND e.currency = 'USD'
                          AND e.amount_minor = ?
                          AND (
                              (a.code = 'stripe_clearing' AND e.direction = 'DEBIT')
                              OR (a.code = ? AND e.direction = 'CREDIT')
                          )
                        """)
                .params(transactionId, amount, "wallet:" + walletId)
                .query(Long.class)
                .single();
        assertThat(matchingEntries).isEqualTo(2);
    }

    private void assertBalance(String walletId, long expected) throws Exception {
        mockMvc.perform(get("/v1/wallets/" + walletId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance_minor").value(expected))
                .andExpect(jsonPath("$.derived_balance_minor").value(expected));
    }
}
