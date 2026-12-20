package dev.ledgerpay.support;

import org.springframework.jdbc.core.simple.JdbcClient;

import static dev.ledgerpay.ledger.InvariantCheckAssertions.assertPassed;
import static org.assertj.core.api.Assertions.assertThat;

public final class ProofAssertions {

    private final JdbcClient jdbc;
    private final dev.ledgerpay.ledger.InvariantService invariantService;

    public ProofAssertions(JdbcClient jdbc, dev.ledgerpay.ledger.InvariantService invariantService) {
        this.jdbc = jdbc;
        this.invariantService = invariantService;
    }

    public void assertAll() {
        assertPassed(invariantService);
        assertNoNegativeWallet();
        assertMoneyConserved();
        assertUniqueBusinessKeys();
    }

    public void assertNoNegativeWallet() {
        long negativeWallets = jdbc.sql("""
                        SELECT count(*)
                        FROM account_balances b
                        JOIN accounts a ON a.id = b.account_id
                        WHERE a.code LIKE 'wallet:%' AND b.balance_minor < 0
                        """)
                .query(Long.class)
                .single();
        assertThat(negativeWallets).isZero();
    }

    public void assertMoneyConserved() {
        long walletBalances = jdbc.sql("""
                        SELECT COALESCE(SUM(b.balance_minor), 0)
                        FROM account_balances b
                        JOIN accounts a ON a.id = b.account_id
                        WHERE a.code LIKE 'wallet:%'
                        """)
                .query(Long.class)
                .single();
        long revenue = jdbc.sql("""
                        SELECT COALESCE(SUM(b.balance_minor), 0)
                        FROM account_balances b
                        JOIN accounts a ON a.id = b.account_id
                        WHERE a.type = 'revenue'
                        """)
                .query(Long.class)
                .single();
        long successfulTopups = jdbc.sql("""
                        SELECT COALESCE(SUM(amount_minor), 0)
                        FROM topups
                        WHERE status = 'COMPLETED'
                        """)
                .query(Long.class)
                .single();
        assertThat(walletBalances + revenue)
                .as("wallet balances + revenue must equal completed top-ups")
                .isEqualTo(successfulTopups);
    }

    public void assertUniqueBusinessKeys() {
        long duplicateTopupTransactions = jdbc.sql("""
                        SELECT count(*)
                        FROM (
                            SELECT business_key
                            FROM ledger_transactions
                            WHERE kind = 'TOPUP'
                            GROUP BY business_key
                            HAVING count(*) > 1
                        ) duplicates
                        """)
                .query(Long.class)
                .single();
        assertThat(duplicateTopupTransactions).isZero();

        long completedTopupWithoutLedger = jdbc.sql("""
                        SELECT count(*)
                        FROM topups t
                        WHERE t.status = 'COMPLETED'
                          AND NOT EXISTS (
                              SELECT 1 FROM ledger_transactions lt
                              WHERE lt.business_key = 'topup:' || t.provider_charge_id
                          )
                        """)
                .query(Long.class)
                .single();
        assertThat(completedTopupWithoutLedger).isZero();
    }
}
