package dev.ledgerpay.ledger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

@Service
public class LedgerService {

    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");

    private final JdbcClient jdbc;

    public LedgerService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public long post(String businessKey, String kind, List<Posting> entries) {
        validate(businessKey, kind, entries);
        validateBalanced(entries);

        var inserted = jdbc.sql("""
                        INSERT INTO ledger_transactions (business_key, kind)
                        VALUES (?, ?)
                        ON CONFLICT (business_key) DO NOTHING
                        RETURNING id
                        """)
                .params(businessKey, kind)
                .query(Long.class)
                .optional();

        if (inserted.isEmpty()) {
            return jdbc.sql("SELECT id FROM ledger_transactions WHERE business_key = ?")
                    .param(businessKey)
                    .query(Long.class)
                    .single();
        }

        long transactionId = inserted.get();

        for (Posting entry : entries) {
            jdbc.sql("""
                            INSERT INTO ledger_entries
                                (transaction_id, account_id, direction, amount_minor, currency)
                            VALUES (?, ?, ?, ?, ?)
                            """)
                    .params(transactionId, entry.accountId(), entry.direction().name(),
                            entry.amountMinor(), entry.currency())
                    .update();
        }

        Map<Long, String> accountTypes = loadAccountTypes(entries);
        Map<BalanceKey, Long> deltas = new TreeMap<>();
        for (Posting entry : entries) {
            String accountType = accountTypes.get(entry.accountId());
            long delta = naturalBalanceDelta(accountType, entry.direction(), entry.amountMinor());
            deltas.merge(new BalanceKey(entry.accountId(), entry.currency()), delta, Long::sum);
        }

        for (BalanceKey key : deltas.keySet()) {
            jdbc.sql("""
                            INSERT INTO account_balances (account_id, currency, balance_minor, version)
                            VALUES (?, ?, 0, 0)
                            ON CONFLICT (account_id, currency) DO NOTHING
                            """)
                    .params(key.accountId(), key.currency())
                    .update();
        }

        Map<BalanceKey, Long> newBalances = new TreeMap<>();
        for (BalanceKey key : deltas.keySet()) {
            long current = jdbc.sql("""
                            SELECT balance_minor
                            FROM account_balances
                            WHERE account_id = ? AND currency = ?
                            FOR UPDATE
                            """)
                    .params(key.accountId(), key.currency())
                    .query(Long.class)
                    .single();

            long updated = Math.addExact(current, deltas.get(key));
            if (updated < 0) {
                throw new InsufficientFundsException(
                        "Insufficient balance for account " + key.accountId() + " in " + key.currency());
            }
            newBalances.put(key, updated);
        }

        for (Map.Entry<BalanceKey, Long> entry : newBalances.entrySet()) {
            BalanceKey key = entry.getKey();
            jdbc.sql("""
                            UPDATE account_balances
                            SET balance_minor = ?, version = version + 1
                            WHERE account_id = ? AND currency = ?
                            """)
                    .params(entry.getValue(), key.accountId(), key.currency())
                    .update();
        }

        return transactionId;
    }

    private static void validate(String businessKey, String kind, List<Posting> entries) {
        if (businessKey == null || businessKey.isBlank()) {
            throw new LedgerValidationException("businessKey is required");
        }
        if (kind == null || kind.isBlank()) {
            throw new LedgerValidationException("kind is required");
        }
        if (entries == null || entries.size() < 2) {
            throw new LedgerValidationException("A ledger transaction needs at least two entries");
        }
        for (Posting entry : entries) {
            if (entry == null) {
                throw new LedgerValidationException("Entries must not be null");
            }
            if (entry.accountId() <= 0) {
                throw new LedgerValidationException("accountId must be positive");
            }
            if (entry.direction() == null) {
                throw new LedgerValidationException("direction is required");
            }
            if (entry.amountMinor() <= 0) {
                throw new LedgerValidationException("amountMinor must be positive");
            }
            if (entry.currency() == null || !CURRENCY.matcher(entry.currency()).matches()) {
                throw new LedgerValidationException("currency must be a 3-letter uppercase code");
            }
        }
    }

    private static void validateBalanced(List<Posting> entries) {
        Map<String, Long> totalsByCurrency = new HashMap<>();
        for (Posting entry : entries) {
            long signedAmount = entry.direction() == Direction.DEBIT
                    ? entry.amountMinor()
                    : -entry.amountMinor();
            totalsByCurrency.merge(entry.currency(), signedAmount, Long::sum);
        }
        if (totalsByCurrency.values().stream().anyMatch(total -> total != 0)) {
            throw new LedgerValidationException("Entries must balance to zero per currency");
        }
    }

    private Map<Long, String> loadAccountTypes(List<Posting> entries) {
        Map<Long, String> accountTypes = new HashMap<>();
        var accountIds = new TreeSet<Long>();
        for (Posting entry : entries) {
            accountIds.add(entry.accountId());
        }
        for (Long accountId : accountIds) {
            String type = jdbc.sql("SELECT type FROM accounts WHERE id = ?")
                    .param(accountId)
                    .query(String.class)
                    .optional()
                    .orElseThrow(() -> new UnknownAccountException("Unknown account id " + accountId));
            accountTypes.put(accountId, type);
        }
        return accountTypes;
    }

    private static long naturalBalanceDelta(String accountType, Direction direction, long amountMinor) {
        boolean debitNormal = "asset".equals(accountType);
        boolean increases = (debitNormal && direction == Direction.DEBIT)
                || (!debitNormal && direction == Direction.CREDIT);
        return increases ? amountMinor : -amountMinor;
    }

    private record BalanceKey(long accountId, String currency) implements Comparable<BalanceKey> {

        @Override
        public int compareTo(BalanceKey other) {
            int byAccount = Long.compare(accountId, other.accountId);
            return byAccount != 0 ? byAccount : currency.compareTo(other.currency);
        }
    }
}
