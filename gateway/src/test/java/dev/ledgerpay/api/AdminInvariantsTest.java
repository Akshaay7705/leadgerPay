package dev.ledgerpay.api;

import dev.ledgerpay.ledger.Direction;
import dev.ledgerpay.ledger.InvariantService;
import dev.ledgerpay.ledger.LedgerService;
import dev.ledgerpay.ledger.Posting;
import dev.ledgerpay.support.ProofIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdminInvariantsTest extends ProofIntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    InvariantService invariantService;

    @Autowired
    LedgerService ledgerService;

    @Autowired
    JdbcClient jdbc;

    @Test
    void adminEndpointRequiresToken() throws Exception {
        mockMvc.perform(get("/admin/invariants"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("unauthorized"));

        mockMvc.perform(get("/admin/invariants").header("X-Admin-Token", "wrong-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("unauthorized"));
    }

    @Test
    void adminEndpointReportsAllInvariantsPass() throws Exception {
        mockMvc.perform(get("/admin/invariants").header("X-Admin-Token", "test-admin-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.passed").value(true))
                .andExpect(jsonPath("$.checks[0].name").value("global_sum_zero"))
                .andExpect(jsonPath("$.checks[0].passed").value(true))
                .andExpect(jsonPath("$.checks[1].name").value("transactions_balanced"))
                .andExpect(jsonPath("$.checks[1].passed").value(true))
                .andExpect(jsonPath("$.checks[2].name").value("cached_balances_match_entries"))
                .andExpect(jsonPath("$.checks[2].passed").value(true))
                .andExpect(jsonPath("$.checks[3].name").value("no_negative_wallet"))
                .andExpect(jsonPath("$.checks[3].passed").value(true))
                .andExpect(jsonPath("$.checks[4].name").value("money_conserved"))
                .andExpect(jsonPath("$.checks[4].passed").value(true));
    }

    @Test
    void invariantDetectsCachedBalanceDrift() {
        long asset = jdbc.sql("INSERT INTO accounts (code, type) VALUES (?, 'asset') RETURNING id")
                .param("asset:test:" + UUID.randomUUID())
                .query(Long.class)
                .single();
        long wallet = jdbc.sql("INSERT INTO accounts (code, type) VALUES (?, 'liability') RETURNING id")
                .param("liability:test:" + UUID.randomUUID())
                .query(Long.class)
                .single();
        ledgerService.post("topup:" + UUID.randomUUID(), "TOPUP", List.of(
                new Posting(asset, Direction.DEBIT, 500, "USD"),
                new Posting(wallet, Direction.CREDIT, 500, "USD")));

        try {
            jdbc.sql("""
                            UPDATE account_balances
                            SET balance_minor = balance_minor + 1
                            WHERE account_id = ? AND currency = 'USD'
                            """)
                    .param(wallet)
                    .update();

            InvariantService.InvariantReport report = invariantService.check();

            assertThat(report.passed()).isFalse();
            assertThat(report.checks())
                    .anySatisfy(check -> {
                        assertThat(check.name()).isEqualTo("cached_balances_match_entries");
                        assertThat(check.passed()).isFalse();
                    });
        } finally {
            jdbc.sql("""
                            UPDATE account_balances
                            SET balance_minor = balance_minor - 1
                            WHERE account_id = ? AND currency = 'USD'
                            """)
                    .param(wallet)
                    .update();
        }

        assertThat(invariantService.check().passed()).isTrue();
    }
}
