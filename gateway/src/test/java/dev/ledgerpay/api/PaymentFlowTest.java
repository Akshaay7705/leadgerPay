package dev.ledgerpay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.idempotency.IdempotencyClaim;
import dev.ledgerpay.idempotency.IdempotencyService;
import dev.ledgerpay.ledger.Direction;
import dev.ledgerpay.ledger.LedgerService;
import dev.ledgerpay.ledger.Posting;
import dev.ledgerpay.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PaymentFlowTest extends PostgresIntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    LedgerService ledgerService;

    @Autowired
    IdempotencyService idempotencyService;

    @Test
    void fullPaymentFlowIsSingleUse() throws Exception {
        String walletId = createWallet("USD");
        fundWallet(walletId, 500);

        mockMvc.perform(get("/v1/wallets/" + walletId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance_minor").value(500))
                .andExpect(jsonPath("$.derived_balance_minor").value(500));

        MvcResult unpaid = mockMvc.perform(get("/v1/resources/report"))
                .andExpect(status().isPaymentRequired())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Payment realm=ledgerpay"))
                .andExpect(jsonPath("$.invoice_id").isString())
                .andExpect(jsonPath("$.amount_minor").value(200))
                .andExpect(jsonPath("$.currency").value("USD"))
                .andExpect(jsonPath("$.pay_url").value("/v1/payments"))
                .andExpect(jsonPath("$.expires_at").isString())
                .andReturn();
        String invoiceId = json(unpaid).get("invoice_id").asText();

        MvcResult paid = postJson("/v1/payments", "pay-" + UUID.randomUUID(), paymentBody(invoiceId, walletId));
        assertThat(paid.getResponse().getStatus()).isEqualTo(201);
        String receipt = json(paid).get("receipt").asText();

        mockMvc.perform(get("/v1/resources/report")
                        .header(HttpHeaders.AUTHORIZATION, "Payment " + receipt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("report"));

        mockMvc.perform(get("/v1/resources/report")
                        .header(HttpHeaders.AUTHORIZATION, "Payment " + receipt))
                .andExpect(status().isPaymentRequired());

        mockMvc.perform(get("/v1/wallets/" + walletId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance_minor").value(300))
                .andExpect(jsonPath("$.derived_balance_minor").value(300));

        long transactionId = jdbc.sql("SELECT id FROM ledger_transactions WHERE business_key = ?")
                .param("payment:" + invoiceId)
                .query(Long.class)
                .single();
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entries WHERE transaction_id = ?")
                .param(transactionId).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("""
                        SELECT count(*)
                        FROM ledger_entries e
                        JOIN accounts a ON a.id = e.account_id
                        WHERE e.transaction_id = ?
                          AND ((a.code = 'revenue' AND e.direction = 'CREDIT' AND e.amount_minor = 200)
                            OR (a.code = 'wallet:' || ? AND e.direction = 'DEBIT' AND e.amount_minor = 200))
                        """)
                .params(transactionId, walletId)
                .query(Long.class)
                .single()).isEqualTo(2);
    }

    @Test
    void reusableResourceAcceptsSameReceiptTwice() throws Exception {
        String walletId = createWallet("USD");
        fundWallet(walletId, 500);
        String invoiceId = requestInvoice("quote");
        String receipt = payInvoice(invoiceId, walletId, "pay-" + UUID.randomUUID());

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(get("/v1/resources/quote")
                            .header(HttpHeaders.AUTHORIZATION, "Payment " + receipt))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value("quote"));
        }
    }

    @Test
    void payingSameInvoiceTwiceDoesNotChargeTwice() throws Exception {
        String walletId = createWallet("USD");
        fundWallet(walletId, 500);
        String invoiceId = requestInvoice("report");

        MvcResult first = postJson("/v1/payments", "pay-a-" + UUID.randomUUID(),
                paymentBody(invoiceId, walletId));
        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        String firstReceipt = json(first).get("receipt").asText();

        MvcResult second = postJson("/v1/payments", "pay-b-" + UUID.randomUUID(),
                paymentBody(invoiceId, walletId));
        assertThat(second.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(second).get("receipt").asText()).isEqualTo(firstReceipt);

        mockMvc.perform(get("/v1/wallets/" + walletId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance_minor").value(300))
                .andExpect(jsonPath("$.derived_balance_minor").value(300));
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_transactions WHERE business_key = ?")
                .param("payment:" + invoiceId)
                .query(Long.class)
                .single()).isEqualTo(1);
    }

    @Test
    void tamperedReceiptIsRejected() throws Exception {
        String walletId = createWallet("USD");
        fundWallet(walletId, 500);
        String invoiceId = requestInvoice("report");
        String receipt = payInvoice(invoiceId, walletId, "pay-" + UUID.randomUUID());

        mockMvc.perform(get("/v1/resources/report")
                        .header(HttpHeaders.AUTHORIZATION, "Payment " + mutatePart(receipt, 1)))
                .andExpect(status().isPaymentRequired());
        mockMvc.perform(get("/v1/resources/report")
                        .header(HttpHeaders.AUTHORIZATION, "Payment " + mutatePart(receipt, 2)))
                .andExpect(status().isPaymentRequired());

        mockMvc.perform(get("/v1/resources/report")
                        .header(HttpHeaders.AUTHORIZATION, "Payment " + receipt))
                .andExpect(status().isOk());
    }

    @Test
    void insufficientFundsReturnsConflictAndReleasesIdempotencyClaim() throws Exception {
        String walletId = createWallet("USD");
        String invoiceId = requestInvoice("report");
        String key = "pay-nsf-" + UUID.randomUUID();

        mockMvc.perform(post("/v1/payments")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paymentBody(invoiceId, walletId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("insufficient_funds"));

        assertThat(invoiceStatus(invoiceId)).isEqualTo("OPEN");
        mockMvc.perform(get("/v1/wallets/" + walletId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance_minor").value(0));

        fundWallet(walletId, 200);
        MvcResult retry = postJson("/v1/payments", key, paymentBody(invoiceId, walletId));
        assertThat(retry.getResponse().getStatus()).isEqualTo(201);
    }

    @Test
    void expiredInvoiceReturnsGone() throws Exception {
        String walletId = createWallet("USD");
        fundWallet(walletId, 500);
        String invoiceId = requestInvoice("report");
        jdbc.sql("UPDATE invoices SET expires_at = now() - interval '1 minute' WHERE id = ?")
                .param(UUID.fromString(invoiceId))
                .update();

        mockMvc.perform(post("/v1/payments")
                        .header("Idempotency-Key", "pay-expired-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paymentBody(invoiceId, walletId)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("invoice_expired"));

        assertThat(invoiceStatus(invoiceId)).isEqualTo("OPEN");
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_transactions WHERE business_key = ?")
                .param("payment:" + invoiceId).query(Long.class).single()).isZero();
    }

    @Test
    void unknownWalletReturnsNotFound() throws Exception {
        String invoiceId = requestInvoice("report");
        UUID unknownWallet = UUID.randomUUID();

        mockMvc.perform(post("/v1/payments")
                        .header("Idempotency-Key", "pay-unknown-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paymentBody(invoiceId, unknownWallet.toString())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("wallet_not_found"));
        assertThat(invoiceStatus(invoiceId)).isEqualTo("OPEN");
    }

    @Test
    void unknownResourceReturnsNotFound() throws Exception {
        mockMvc.perform(get("/v1/resources/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("resource_not_found"));
    }

    @Test
    void idempotencyKeyReplaysAndRejectsDifferentBody() throws Exception {
        String walletKey = "wallet-idem-" + UUID.randomUUID();
        MvcResult firstWallet = postJson("/v1/wallets", walletKey, "{\"currency\":\"USD\"}");
        assertThat(firstWallet.getResponse().getStatus()).isEqualTo(201);
        String firstWalletBody = firstWallet.getResponse().getContentAsString();
        String walletId = json(firstWallet).get("wallet_id").asText();

        MvcResult replayWallet = postJson("/v1/wallets", walletKey, "{\"currency\":\"USD\"}");
        assertThat(replayWallet.getResponse().getStatus()).isEqualTo(201);
        assertThat(replayWallet.getResponse().getContentAsString()).isEqualTo(firstWalletBody);
        assertThat(jdbc.sql("SELECT count(*) FROM wallets WHERE id = ?")
                .param(UUID.fromString(walletId)).query(Long.class).single()).isEqualTo(1);

        mockMvc.perform(post("/v1/wallets")
                        .header("Idempotency-Key", walletKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"EUR\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("idempotency_key_conflict"));

        fundWallet(walletId, 500);
        String invoiceId = requestInvoice("report");
        String paymentKey = "pay-idem-" + UUID.randomUUID();
        MvcResult firstPay = postJson("/v1/payments", paymentKey, paymentBody(invoiceId, walletId));
        assertThat(firstPay.getResponse().getStatus()).isEqualTo(201);
        MvcResult replayPay = postJson("/v1/payments", paymentKey, paymentBody(invoiceId, walletId));
        assertThat(replayPay.getResponse().getStatus()).isEqualTo(201);
        assertThat(replayPay.getResponse().getContentAsString())
                .isEqualTo(firstPay.getResponse().getContentAsString());
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_transactions WHERE business_key = ?")
                .param("payment:" + invoiceId).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT count(*)
                        FROM ledger_entries e
                        JOIN ledger_transactions t ON t.id = e.transaction_id
                        WHERE t.business_key = ?
                        """)
                .param("payment:" + invoiceId).query(Long.class).single()).isEqualTo(2);

        mockMvc.perform(post("/v1/payments")
                        .header("Idempotency-Key", paymentKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paymentBody(invoiceId, UUID.randomUUID().toString())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("idempotency_key_conflict"));
    }

    @Test
    void missingIdempotencyKeyIsRejected() throws Exception {
        mockMvc.perform(post("/v1/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"USD\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("idempotency_key_required"));

        mockMvc.perform(post("/v1/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paymentBody(UUID.randomUUID().toString(), UUID.randomUUID().toString())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("idempotency_key_required"));
    }

    @Test
    void inProgressIdempotencyKeyReturnsConflict() throws Exception {
        String key = "in-progress-" + UUID.randomUUID();
        String canonical = objectMapper.writeValueAsString(new WalletRequest("USD"));
        IdempotencyClaim claim = idempotencyService.claim(
                "POST /v1/wallets", key, IdempotencyService.requestHash(canonical), "USD");
        try {
            mockMvc.perform(post("/v1/wallets")
                            .header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"currency\":\"USD\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("idempotency_in_progress"));
        } finally {
            idempotencyService.release("POST /v1/wallets", key, claim.ownerToken());
        }
    }

    private String createWallet(String currency) throws Exception {
        MvcResult result = postJson("/v1/wallets", "wallet-" + UUID.randomUUID(),
                "{\"currency\":\"" + currency + "\"}");
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        return json(result).get("wallet_id").asText();
    }

    private void fundWallet(String walletId, long amount) {
        UUID id = UUID.fromString(walletId);
        String currency = jdbc.sql("SELECT currency FROM wallets WHERE id = ?")
                .param(id).query(String.class).single();
        long walletAccountId = jdbc.sql("SELECT account_id FROM wallets WHERE id = ?")
                .param(id).query(Long.class).single();
        long clearingAccountId = jdbc.sql("SELECT id FROM accounts WHERE code = 'stripe_clearing'")
                .query(Long.class).single();
        ledgerService.post("topup:" + UUID.randomUUID(), "TOPUP", List.of(
                new Posting(clearingAccountId, Direction.DEBIT, amount, currency),
                new Posting(walletAccountId, Direction.CREDIT, amount, currency)));
    }

    private String requestInvoice(String resourceId) throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/resources/" + resourceId))
                .andExpect(status().isPaymentRequired())
                .andReturn();
        return json(result).get("invoice_id").asText();
    }

    private String payInvoice(String invoiceId, String walletId, String key) throws Exception {
        MvcResult result = postJson("/v1/payments", key, paymentBody(invoiceId, walletId));
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        return json(result).get("receipt").asText();
    }

    private MvcResult postJson(String path, String idempotencyKey, String body) throws Exception {
        MockHttpServletRequestBuilder request = post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return mockMvc.perform(request).andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private String invoiceStatus(String invoiceId) {
        return jdbc.sql("SELECT status FROM invoices WHERE id = ?")
                .param(UUID.fromString(invoiceId))
                .query(String.class)
                .single();
    }

    private static String paymentBody(String invoiceId, String walletId) {
        return "{\"invoice_id\":\"" + invoiceId + "\",\"wallet_id\":\"" + walletId + "\"}";
    }

    private static String mutatePart(String token, int partIndex) {
        String[] parts = token.split("\\.", -1);
        char[] chars = parts[partIndex].toCharArray();
        chars[chars.length - 1] = chars[chars.length - 1] == 'A' ? 'B' : 'A';
        parts[partIndex] = new String(chars);
        return String.join(".", parts);
    }
}
