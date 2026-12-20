package dev.ledgerpay.ledger;

import dev.ledgerpay.support.PostgresIntegrationTest;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerServiceTest extends PostgresIntegrationTest {

    @Autowired
    LedgerService ledgerService;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void seededChartOfAccountsExists() {
        assertThat(accountType("stripe_clearing")).isEqualTo("asset");
        assertThat(accountType("revenue")).isEqualTo("revenue");
    }

    @Test
    void balancedPostCreatesEntriesAndUpdatesBalances() {
        long asset = createAccount("asset:test:" + UUID.randomUUID(), "asset");
        long wallet = createWallet();

        long transactionId = ledgerService.post("topup:" + UUID.randomUUID(), "TOPUP", List.of(
                new Posting(asset, Direction.DEBIT, 500, "USD"),
                new Posting(wallet, Direction.CREDIT, 500, "USD")));

        assertThat(balance(asset, "USD")).isEqualTo(500);
        assertThat(balance(wallet, "USD")).isEqualTo(500);
        assertThat(version(wallet)).isEqualTo(1);

        List<EntryRow> entries = jdbc.sql("""
                        SELECT account_id, direction, amount_minor, currency
                        FROM ledger_entries
                        WHERE transaction_id = ?
                        ORDER BY id
                        """)
                .param(transactionId)
                .query((rs, rowNum) -> new EntryRow(
                        rs.getLong("account_id"),
                        rs.getString("direction"),
                        rs.getLong("amount_minor"),
                        rs.getString("currency")))
                .list();

        assertThat(entries).containsExactly(
                new EntryRow(asset, "DEBIT", 500, "USD"),
                new EntryRow(wallet, "CREDIT", 500, "USD"));
    }

    @Test
    void unbalancedPostIsRejectedByDatabase() {
        long asset = createAccount("asset:test:" + UUID.randomUUID(), "asset");
        long wallet = createWallet();
        String businessKey = "raw-unbalanced:" + UUID.randomUUID();
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            long transactionId = jdbc.sql("""
                            INSERT INTO ledger_transactions (business_key, kind)
                            VALUES (?, 'RAW')
                            RETURNING id
                            """)
                    .params(businessKey)
                    .query(Long.class)
                    .single();

            jdbc.sql("""
                            INSERT INTO ledger_entries
                                (transaction_id, account_id, direction, amount_minor, currency)
                            VALUES (?, ?, 'DEBIT', 500, 'USD')
                            """)
                    .params(transactionId, asset)
                    .update();

            jdbc.sql("""
                            INSERT INTO ledger_entries
                                (transaction_id, account_id, direction, amount_minor, currency)
                            VALUES (?, ?, 'CREDIT', 400, 'USD')
                            """)
                    .params(transactionId, wallet)
                    .update();
        })).satisfies(exception -> assertThat(messages(exception)).contains("does not balance"));

        assertThat(transactionCount(businessKey)).isZero();
    }

    @Test
    void ledgerTablesRejectUpdateDeleteAndTruncate() {
        long asset = createAccount("asset:test:" + UUID.randomUUID(), "asset");
        long wallet = createWallet();
        long transactionId = ledgerService.post("topup:" + UUID.randomUUID(), "TOPUP", List.of(
                new Posting(asset, Direction.DEBIT, 500, "USD"),
                new Posting(wallet, Direction.CREDIT, 500, "USD")));
        long entryId = jdbc.sql("SELECT id FROM ledger_entries WHERE transaction_id = ? ORDER BY id LIMIT 1")
                .param(transactionId)
                .query(Long.class)
                .single();

        assertRejected(() -> jdbc.sql("UPDATE ledger_entries SET amount_minor = 1 WHERE id = ?")
                .param(entryId).update(), "append-only");
        assertRejected(() -> jdbc.sql("DELETE FROM ledger_entries WHERE id = ?")
                .param(entryId).update(), "append-only");
        assertRejected(() -> jdbc.sql("UPDATE ledger_transactions SET kind = 'CHANGED' WHERE id = ?")
                .param(transactionId).update(), "append-only");
        assertRejected(() -> jdbc.sql("DELETE FROM ledger_transactions WHERE id = ?")
                .param(transactionId).update(), "append-only");
        assertRejected(() -> jdbc.sql("TRUNCATE ledger_entries").update(), "append-only");
        assertRejected(() -> jdbc.sql("TRUNCATE ledger_transactions CASCADE").update(), "append-only");

        assertThat(entryCount(transactionId)).isEqualTo(2);
    }

    @Test
    void duplicateBusinessKeyDoesNotDoublePost() {
        long asset = createAccount("asset:test:" + UUID.randomUUID(), "asset");
        long wallet = createWallet();
        String businessKey = "topup:" + UUID.randomUUID();

        long first = ledgerService.post(businessKey, "TOPUP", List.of(
                new Posting(asset, Direction.DEBIT, 500, "USD"),
                new Posting(wallet, Direction.CREDIT, 500, "USD")));
        long second = ledgerService.post(businessKey, "TOPUP", List.of(
                new Posting(asset, Direction.DEBIT, 999, "USD"),
                new Posting(wallet, Direction.CREDIT, 999, "USD")));

        assertThat(second).isEqualTo(first);
        assertThat(transactionCount(businessKey)).isEqualTo(1);
        assertThat(entryCount(first)).isEqualTo(2);
        assertThat(balance(asset, "USD")).isEqualTo(500);
        assertThat(balance(wallet, "USD")).isEqualTo(500);
        assertThat(version(wallet)).isEqualTo(1);
    }

    @Test
    void overdraftIsRejected() {
        long asset = createAccount("asset:test:" + UUID.randomUUID(), "asset");
        long wallet = createWallet();
        long revenue = createAccount("revenue:test:" + UUID.randomUUID(), "revenue");
        ledgerService.post("topup:" + UUID.randomUUID(), "TOPUP", List.of(
                new Posting(asset, Direction.DEBIT, 500, "USD"),
                new Posting(wallet, Direction.CREDIT, 500, "USD")));
        String paymentKey = "payment:" + UUID.randomUUID();

        assertThatThrownBy(() -> ledgerService.post(paymentKey, "PAYMENT", List.of(
                new Posting(wallet, Direction.DEBIT, 600, "USD"),
                new Posting(revenue, Direction.CREDIT, 600, "USD"))))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(transactionCount(paymentKey)).isZero();
        assertThat(balance(wallet, "USD")).isEqualTo(500);
        assertThat(balance(revenue, "USD")).isZero();
        assertThat(version(wallet)).isEqualTo(1);

        assertRejected(() -> jdbc.sql("""
                        UPDATE account_balances
                        SET balance_minor = -1
                        WHERE account_id = ? AND currency = 'USD'
                        """)
                .param(wallet).update(), "violates check constraint");
    }

    @Test
    void concurrentOppositePostsDoNotDeadlock() throws Exception {
        long fundingAsset = createAccount("asset:test:" + UUID.randomUUID(), "asset");
        long walletA = createWallet();
        long walletB = createWallet();
        ledgerService.post("topup:" + UUID.randomUUID(), "TOPUP", List.of(
                new Posting(fundingAsset, Direction.DEBIT, 1000, "USD"),
                new Posting(walletA, Direction.CREDIT, 500, "USD"),
                new Posting(walletB, Direction.CREDIT, 500, "USD")));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Void> aToB = pool.submit(() -> {
                start.await();
                for (int i = 0; i < 20; i++) {
                    ledgerService.post("transfer:a:" + UUID.randomUUID(), "TRANSFER", List.of(
                            new Posting(walletA, Direction.DEBIT, 1, "USD"),
                            new Posting(walletB, Direction.CREDIT, 1, "USD")));
                }
                return null;
            });
            Future<Void> bToA = pool.submit(() -> {
                start.await();
                for (int i = 0; i < 20; i++) {
                    ledgerService.post("transfer:b:" + UUID.randomUUID(), "TRANSFER", List.of(
                            new Posting(walletB, Direction.DEBIT, 1, "USD"),
                            new Posting(walletA, Direction.CREDIT, 1, "USD")));
                }
                return null;
            });

            start.countDown();
            aToB.get(30, TimeUnit.SECONDS);
            bToA.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(balance(walletA, "USD")).isEqualTo(500);
        assertThat(balance(walletB, "USD")).isEqualTo(500);
    }

    private long createAccount(String code, String type) {
        return jdbc.sql("INSERT INTO accounts (code, type) VALUES (?, ?) RETURNING id")
                .params(code, type)
                .query(Long.class)
                .single();
    }

    private long createWallet() {
        return createAccount("wallet:" + UUID.randomUUID(), "liability");
    }

    private String accountType(String code) {
        return jdbc.sql("SELECT type FROM accounts WHERE code = ?")
                .param(code)
                .query(String.class)
                .single();
    }

    private long balance(long accountId, String currency) {
        return jdbc.sql("""
                        SELECT balance_minor
                        FROM account_balances
                        WHERE account_id = ? AND currency = ?
                        """)
                .params(accountId, currency)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    private long version(long accountId) {
        return jdbc.sql("SELECT version FROM account_balances WHERE account_id = ? AND currency = 'USD'")
                .param(accountId)
                .query(Long.class)
                .single();
    }

    private long transactionCount(String businessKey) {
        return jdbc.sql("SELECT count(*) FROM ledger_transactions WHERE business_key = ?")
                .param(businessKey)
                .query(Long.class)
                .single();
    }

    private long entryCount(long transactionId) {
        return jdbc.sql("SELECT count(*) FROM ledger_entries WHERE transaction_id = ?")
                .param(transactionId)
                .query(Long.class)
                .single();
    }

    private static void assertRejected(ThrowingCallable action, String expectedMessagePart) {
        assertThatThrownBy(action)
                .satisfies(exception -> assertThat(messages(exception)).contains(expectedMessagePart));
    }

    private static String messages(Throwable throwable) {
        StringBuilder messages = new StringBuilder();
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            messages.append(current.getMessage()).append('\n');
        }
        return messages.toString();
    }

    private record EntryRow(long accountId, String direction, long amountMinor, String currency) {
    }
}
