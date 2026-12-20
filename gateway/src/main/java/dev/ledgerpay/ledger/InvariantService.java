package dev.ledgerpay.ledger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class InvariantService {

    private final JdbcClient jdbc;

    public InvariantService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public InvariantReport check() {
        List<InvariantCheck> checks = List.of(
                new InvariantCheck("global_sum_zero", globalSumZero()),
                new InvariantCheck("transactions_balanced", transactionsBalanced()),
                new InvariantCheck("cached_balances_match_entries", cachedBalancesMatchEntries()),
                new InvariantCheck("no_negative_wallet", noNegativeWallet()),
                new InvariantCheck("money_conserved", moneyConserved())
        );
        boolean passed = checks.stream().allMatch(InvariantCheck::passed);
        return new InvariantReport(passed, checks);
    }

    private boolean globalSumZero() {
        return jdbc.sql("""
                        SELECT COALESCE(SUM(CASE WHEN direction = 'DEBIT' THEN amount_minor ELSE -amount_minor END), 0) = 0
                        FROM ledger_entries
                        """)
                .query(Boolean.class)
                .single();
    }

    private boolean transactionsBalanced() {
        return jdbc.sql("""
                        SELECT NOT EXISTS (
                                   SELECT 1
                                   FROM ledger_transactions t
                                   LEFT JOIN ledger_entries e ON e.transaction_id = t.id
                                   GROUP BY t.id
                                   HAVING COUNT(e.id) < 2
                                      OR COALESCE(SUM(CASE WHEN e.direction = 'DEBIT' THEN e.amount_minor ELSE -e.amount_minor END), 0) <> 0
                               )
                           AND NOT EXISTS (
                                   SELECT 1
                                   FROM ledger_entries e
                                   GROUP BY e.transaction_id, e.currency
                                   HAVING SUM(CASE WHEN e.direction = 'DEBIT' THEN e.amount_minor ELSE -e.amount_minor END) <> 0
                               )
                        """)
                .query(Boolean.class)
                .single();
    }

    private boolean cachedBalancesMatchEntries() {
        return jdbc.sql("""
                        WITH entry_balances AS (
                            SELECT e.account_id,
                                   e.currency,
                                   SUM(CASE
                                           WHEN (a.type = 'asset' AND e.direction = 'DEBIT')
                                             OR (a.type <> 'asset' AND e.direction = 'CREDIT')
                                           THEN e.amount_minor
                                           ELSE -e.amount_minor
                                       END) AS computed_balance
                            FROM ledger_entries e
                            JOIN accounts a ON a.id = e.account_id
                            GROUP BY e.account_id, e.currency
                        )
                        SELECT NOT EXISTS (
                            SELECT 1
                            FROM account_balances b
                            FULL OUTER JOIN entry_balances eb
                              ON eb.account_id = b.account_id AND eb.currency = b.currency
                            WHERE COALESCE(b.balance_minor, 0) <> COALESCE(eb.computed_balance, 0)
                        )
                        """)
                .query(Boolean.class)
                .single();
    }

    private boolean noNegativeWallet() {
        return jdbc.sql("""
                        SELECT NOT EXISTS (
                            SELECT 1
                            FROM account_balances b
                            JOIN accounts a ON a.id = b.account_id
                            WHERE a.code LIKE 'wallet:%' AND b.balance_minor < 0
                        )
                        """)
                .query(Boolean.class)
                .single();
    }

    private boolean moneyConserved() {
        return jdbc.sql("""
                        WITH wallet_and_revenue AS (
                            SELECT b.currency, SUM(b.balance_minor) AS total
                            FROM account_balances b
                            JOIN accounts a ON a.id = b.account_id
                            WHERE a.code LIKE 'wallet:%' OR a.type = 'revenue'
                            GROUP BY b.currency
                        ),
                        completed_topups AS (
                            SELECT currency, SUM(amount_minor) AS total
                            FROM topups
                            WHERE status = 'COMPLETED'
                            GROUP BY currency
                        )
                        SELECT NOT EXISTS (
                            SELECT 1
                            FROM wallet_and_revenue w
                            FULL OUTER JOIN completed_topups t ON t.currency = w.currency
                            WHERE COALESCE(w.total, 0) <> COALESCE(t.total, 0)
                        )
                        """)
                .query(Boolean.class)
                .single();
    }

    public record InvariantCheck(String name, boolean passed) {
    }

    public record InvariantReport(boolean passed, List<InvariantCheck> checks) {
    }
}
