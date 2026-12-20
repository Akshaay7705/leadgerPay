package dev.ledgerpay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.provider.ChargeResult;
import dev.ledgerpay.provider.FakePaymentProvider;
import dev.ledgerpay.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReconciliationTest extends PostgresIntegrationTest {

    private static final String ADMIN_TOKEN = "test-admin-token";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    FakePaymentProvider fakePaymentProvider;

    @BeforeEach
    void resetProvider() {
        fakePaymentProvider.reset();
    }

    @Test
    void crashBeforeLedgerCommitIsDetectedAndRepairedIdempotently() throws Exception {
        String walletId = createWallet("USD");
        UUID topupId = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO topups (id, wallet_id, amount_minor, currency, status)
                        VALUES (?, ?, 500, 'USD', 'PENDING')
                        """)
                .params(topupId, UUID.fromString(walletId))
                .update();

        // Provider succeeds, but the database transaction that would post the ledger never ran.
        ChargeResult chargeResult = fakePaymentProvider.charge(
                topupId, 500, "USD", "crash-" + topupId);
        String chargeId = chargeResult.providerChargeId();

        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(60);

        JsonNode detected = postReconciliation(from, to, false, ADMIN_TOKEN);
        String reportId = detected.get("report_id").asText();
        JsonNode missingItem = itemForCharge(detected, chargeId);
        assertThat(missingItem.get("category").asText()).isEqualTo("MISSING_IN_LEDGER");
        assertThat(missingItem.get("topup_id").asText()).isEqualTo(topupId.toString());
        assertThat(missingItem.get("wallet_id").asText()).isEqualTo(walletId);
        assertThat(missingItem.get("repaired").asBoolean()).isFalse();
        assertThat(detected.get("repair").asBoolean()).isFalse();

        assertThat(jdbc.sql("SELECT report->>'report_id' FROM reconciliation_reports WHERE id = ?")
                .param(UUID.fromString(reportId))
                .query(String.class)
                .optional()).contains(reportId);
        assertThat(topupStatus(topupId)).isEqualTo("PENDING");
        assertThat(ledgerTransactionCount(chargeId)).isZero();
        assertBalance(walletId, 0);
        assertThat(completedEventCount(walletId)).isZero();

        JsonNode repaired = postReconciliation(from, to, true, ADMIN_TOKEN);
        JsonNode repairedItem = itemForCharge(repaired, chargeId);
        assertThat(repaired.get("repair").asBoolean()).isTrue();
        assertThat(repairedItem.get("category").asText()).isEqualTo("MISSING_IN_LEDGER");
        assertThat(repairedItem.get("repaired").asBoolean()).isTrue();
        assertThat(repaired.get("summary").get("repaired").asLong()).isGreaterThanOrEqualTo(1);

        assertThat(topupStatus(topupId)).isEqualTo("COMPLETED");
        assertThat(topupProviderChargeId(topupId)).isEqualTo(chargeId);
        assertThat(ledgerTransactionCount(chargeId)).isEqualTo(1);
        assertLedgerHasTopupEntries(chargeId, walletId, 500);
        assertBalance(walletId, 500);
        assertThat(completedEventCount(walletId)).isEqualTo(1);

        long ledgerTransactionsBefore = totalLedgerTransactions();
        long ledgerEntriesBefore = totalLedgerEntries();
        long outboxBefore = outboxCount();
        long reportsBefore = reportCount();

        JsonNode secondRepair = postReconciliation(from, to, true, ADMIN_TOKEN);
        JsonNode matchedItem = itemForCharge(secondRepair, chargeId);
        assertThat(matchedItem.get("category").asText()).isEqualTo("MATCHED");
        assertThat(matchedItem.get("repaired").asBoolean()).isFalse();
        assertThat(secondRepair.get("summary").get("repaired").asLong()).isZero();

        assertThat(totalLedgerTransactions()).isEqualTo(ledgerTransactionsBefore);
        assertThat(totalLedgerEntries()).isEqualTo(ledgerEntriesBefore);
        assertThat(outboxCount()).isEqualTo(outboxBefore);
        assertThat(reportCount()).isEqualTo(reportsBefore + 1);
        assertThat(ledgerTransactionCount(chargeId)).isEqualTo(1);
        assertBalance(walletId, 500);
    }

    @Test
    void amountMismatchIsReportedButNotChanged() throws Exception {
        String walletId = createWallet("USD");
        MvcResult topup = postTopup(walletId, 500);
        JsonNode topupJson = json(topup);
        UUID topupId = UUID.fromString(topupJson.get("topup_id").asText());
        String chargeId = topupJson.get("provider_charge_id").asText();

        // Corrupt our copy: the provider charged 500, but our top-up row says 600.
        jdbc.sql("UPDATE topups SET amount_minor = 600 WHERE id = ?")
                .param(topupId)
                .update();

        long ledgerTransactionsBefore = totalLedgerTransactions();
        long ledgerEntriesBefore = totalLedgerEntries();
        long outboxBefore = outboxCount();
        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(60);

        JsonNode report = postReconciliation(from, to, true, ADMIN_TOKEN);
        JsonNode item = itemForCharge(report, chargeId);
        assertThat(item.get("category").asText()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(item.get("repaired").asBoolean()).isFalse();
        assertThat(item.get("message").asText()).contains("500").contains("600");
        assertThat(report.get("summary").get("amount_mismatch").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(report.get("summary").get("repaired").asLong()).isZero();

        assertThat(jdbc.sql("SELECT amount_minor FROM topups WHERE id = ?")
                .param(topupId).query(Long.class).single()).isEqualTo(600);
        assertThat(topupStatus(topupId)).isEqualTo("COMPLETED");
        assertThat(totalLedgerTransactions()).isEqualTo(ledgerTransactionsBefore);
        assertThat(totalLedgerEntries()).isEqualTo(ledgerEntriesBefore);
        assertThat(outboxCount()).isEqualTo(outboxBefore);
        assertLedgerHasTopupEntries(chargeId, walletId, 500);
        assertBalance(walletId, 500);
    }

    @Test
    void completedTopupMissingAtProviderIsReportedAndNotChanged() throws Exception {
        String walletId = createWallet("USD");
        JsonNode topupJson = json(postTopup(walletId, 500));
        String chargeId = topupJson.get("provider_charge_id").asText();

        // Simulate the provider no longer knowing about this charge.
        fakePaymentProvider.reset();

        long ledgerTransactionsBefore = totalLedgerTransactions();
        long ledgerEntriesBefore = totalLedgerEntries();
        long outboxBefore = outboxCount();
        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(60);

        JsonNode report = postReconciliation(from, to, true, ADMIN_TOKEN);
        JsonNode item = itemForCharge(report, chargeId);
        assertThat(item.get("category").asText()).isEqualTo("MISSING_AT_PROVIDER");
        assertThat(item.get("repaired").asBoolean()).isFalse();
        assertThat(report.get("summary").get("missing_at_provider").asLong())
                .isGreaterThanOrEqualTo(1);
        assertThat(report.get("summary").get("repaired").asLong()).isZero();

        assertThat(totalLedgerTransactions()).isEqualTo(ledgerTransactionsBefore);
        assertThat(totalLedgerEntries()).isEqualTo(ledgerEntriesBefore);
        assertThat(outboxCount()).isEqualTo(outboxBefore);
        assertThat(ledgerTransactionCount(chargeId)).isEqualTo(1);
        assertBalance(walletId, 500);
    }

    @Test
    void duplicateLedgerEntriesAreReportedAndNotChanged() throws Exception {
        String walletId = createWallet("USD");
        JsonNode topupJson = json(postTopup(walletId, 500));
        String chargeId = topupJson.get("provider_charge_id").asText();

        long transactionId = jdbc.sql(
                        "SELECT id FROM ledger_transactions WHERE business_key = ?")
                .param("topup:" + chargeId)
                .query(Long.class)
                .single();
        long clearingAccountId = accountId("stripe_clearing");
        long walletAccountId = accountId("wallet:" + walletId);

        // Append a duplicate balanced debit/credit pair to the same ledger transaction.
        jdbc.sql("""
                        INSERT INTO ledger_entries (transaction_id, account_id, direction, amount_minor, currency)
                        VALUES (?, ?, 'DEBIT', 500, 'USD'), (?, ?, 'CREDIT', 500, 'USD')
                        """)
                .params(transactionId, clearingAccountId, transactionId, walletAccountId)
                .update();
        jdbc.sql("""
                        UPDATE account_balances
                        SET balance_minor = balance_minor + 500, version = version + 1
                        WHERE currency = 'USD' AND account_id IN (?, ?)
                        """)
                .params(clearingAccountId, walletAccountId)
                .update();

        long ledgerTransactionsBefore = totalLedgerTransactions();
        long ledgerEntriesBefore = totalLedgerEntries();
        long outboxBefore = outboxCount();
        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(60);

        JsonNode report = postReconciliation(from, to, true, ADMIN_TOKEN);
        JsonNode item = itemForCharge(report, chargeId);
        assertThat(item.get("category").asText()).isEqualTo("DUPLICATE_IN_LEDGER");
        assertThat(item.get("repaired").asBoolean()).isFalse();
        assertThat(item.get("message").asText()).contains("4 entries");
        assertThat(report.get("summary").get("duplicate_in_ledger").asLong())
                .isGreaterThanOrEqualTo(1);
        assertThat(report.get("summary").get("repaired").asLong()).isZero();

        assertThat(totalLedgerTransactions()).isEqualTo(ledgerTransactionsBefore);
        assertThat(totalLedgerEntries()).isEqualTo(ledgerEntriesBefore);
        assertThat(outboxCount()).isEqualTo(outboxBefore);
        assertThat(jdbc.sql("""
                        SELECT count(*)
                        FROM ledger_entries
                        WHERE transaction_id = ?
                        """)
                .param(transactionId)
                .query(Long.class)
                .single()).isEqualTo(4);
    }

    @Test
    void reconciliationEndpointRequiresAdminTokenAndValidWindow() throws Exception {
        mockMvc.perform(post("/admin/reconciliation/run")
                        .param("from", Instant.now().minusSeconds(60).toString())
                        .param("to", Instant.now().toString()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("unauthorized"));

        mockMvc.perform(post("/admin/reconciliation/run")
                        .header("X-Admin-Token", ADMIN_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"));

        mockMvc.perform(post("/admin/reconciliation/run")
                        .header("X-Admin-Token", ADMIN_TOKEN)
                        .param("from", "not-a-date")
                        .param("to", Instant.now().toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"));

        mockMvc.perform(post("/admin/reconciliation/run")
                        .header("X-Admin-Token", ADMIN_TOKEN)
                        .param("from", Instant.now().toString())
                        .param("to", Instant.now().minusSeconds(60).toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"));
    }

    private JsonNode postReconciliation(Instant from, Instant to, boolean repair, String token)
            throws Exception {
        MvcResult result = mockMvc.perform(post("/admin/reconciliation/run")
                        .header("X-Admin-Token", token)
                        .param("from", from.toString())
                        .param("to", to.toString())
                        .param("repair", String.valueOf(repair)))
                .andExpect(status().isOk())
                .andReturn();
        return json(result);
    }

    private JsonNode itemForCharge(JsonNode report, String chargeId) {
        for (JsonNode item : report.get("items")) {
            if (chargeId.equals(item.get("provider_charge_id").asText())) {
                return item;
            }
        }
        throw new AssertionError("No reconciliation item for charge " + chargeId
                + " in report " + report);
    }

    private String createWallet(String currency) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/wallets")
                        .header("Idempotency-Key", "recon-wallet-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"" + currency + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return json(result).get("wallet_id").asText();
    }

    private MvcResult postTopup(String walletId, long amountMinor) throws Exception {
        return mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                        .header("Idempotency-Key", "recon-topup-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":" + amountMinor + ",\"currency\":\"USD\"}"))
                .andExpect(status().isCreated())
                .andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private void assertBalance(String walletId, long expected) throws Exception {
        mockMvc.perform(get("/v1/wallets/" + walletId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance_minor").value(expected))
                .andExpect(jsonPath("$.derived_balance_minor").value(expected));
    }

    private void assertLedgerHasTopupEntries(String chargeId, String walletId, long amount) {
        long transactionId = jdbc.sql(
                        "SELECT id FROM ledger_transactions WHERE business_key = ?")
                .param("topup:" + chargeId)
                .query(Long.class)
                .single();
        long matching = jdbc.sql("""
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
        assertThat(matching).isEqualTo(2);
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

    private long ledgerTransactionCount(String chargeId) {
        return jdbc.sql("SELECT count(*) FROM ledger_transactions WHERE business_key = ?")
                .param("topup:" + chargeId)
                .query(Long.class)
                .single();
    }

    private long completedEventCount(String walletId) {
        return jdbc.sql("""
                        SELECT count(*)
                        FROM outbox_events
                        WHERE aggregate_id = ? AND type = 'topup.completed'
                        """)
                .param(walletId)
                .query(Long.class)
                .single();
    }

    private long totalLedgerTransactions() {
        return jdbc.sql("SELECT count(*) FROM ledger_transactions").query(Long.class).single();
    }

    private long totalLedgerEntries() {
        return jdbc.sql("SELECT count(*) FROM ledger_entries").query(Long.class).single();
    }

    private long outboxCount() {
        return jdbc.sql("SELECT count(*) FROM outbox_events").query(Long.class).single();
    }

    private long reportCount() {
        return jdbc.sql("SELECT count(*) FROM reconciliation_reports").query(Long.class).single();
    }

    private long accountId(String code) {
        return jdbc.sql("SELECT id FROM accounts WHERE code = ?")
                .param(code)
                .query(Long.class)
                .single();
    }
}
