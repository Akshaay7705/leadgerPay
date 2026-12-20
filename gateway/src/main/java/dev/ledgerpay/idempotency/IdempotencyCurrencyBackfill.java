package dev.ledgerpay.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Backfills {@code idempotency_keys.currency} for rows created before the expand migration.
 *
 * <p>The job is idempotent (it only touches rows where currency IS NULL) and resumable (each
 * batch is committed in its own transaction, so after a crash a re-run continues with the
 * remaining NULL rows). The verification query is {@link #countUnbackfilled()} and must return
 * zero before the contract migration sets NOT NULL.
 */
@Service
public class IdempotencyCurrencyBackfill {

    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public IdempotencyCurrencyBackfill(JdbcClient jdbc,
                                       ObjectMapper objectMapper,
                                       PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public BackfillResult run(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        long batches = 0;
        long updated = 0;
        long unknown = 0;
        while (true) {
            BatchResult batch = runBatch(batchSize);
            if (batch.scanned() == 0) {
                break;
            }
            batches++;
            updated += batch.updated();
            unknown += batch.unknown();
            if (batch.scanned() < batchSize) {
                break;
            }
        }
        return new BackfillResult(batches, updated, unknown, countUnbackfilled());
    }

    /**
     * Runs one committed batch. Exposed so an operator or test can resume after a crash;
     * subsequent calls pick up the remaining NULL rows.
     */
    public BatchResult runBatch(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        BatchResult result = transactionTemplate.execute(status -> backfillBatch(batchSize));
        return result == null ? new BatchResult(0, 0, 0) : result;
    }

    /**
     * Verification query: number of rows still missing the new mandatory column.
     */
    public long countUnbackfilled() {
        return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE currency IS NULL")
                .query(Long.class)
                .single();
    }

    private BatchResult backfillBatch(int batchSize) {
        List<LegacyRow> rows = jdbc.sql("""
                        SELECT endpoint, idempotency_key, response_body
                        FROM idempotency_keys
                        WHERE currency IS NULL
                        ORDER BY endpoint, idempotency_key
                        LIMIT ?
                        """)
                .param(batchSize)
                .query((rs, rowNum) -> new LegacyRow(
                        rs.getString("endpoint"),
                        rs.getString("idempotency_key"),
                        rs.getString("response_body")))
                .list();

        long updated = 0;
        long unknown = 0;
        for (LegacyRow row : rows) {
            String currency = deriveCurrency(row.responseBody());
            if (IdempotencyService.UNKNOWN_CURRENCY.equals(currency)) {
                unknown++;
            }
            updated += jdbc.sql("""
                            UPDATE idempotency_keys
                            SET currency = ?
                            WHERE endpoint = ? AND idempotency_key = ? AND currency IS NULL
                            """)
                    .params(currency, row.endpoint(), row.idempotencyKey())
                    .update();
        }
        return new BatchResult(rows.size(), updated, unknown);
    }

    private String deriveCurrency(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return IdempotencyService.UNKNOWN_CURRENCY;
        }
        JsonNode body;
        try {
            body = objectMapper.readTree(responseBody);
        } catch (JsonProcessingException exception) {
            return IdempotencyService.UNKNOWN_CURRENCY;
        }
        JsonNode currency = body.get("currency");
        if (currency != null && currency.isTextual() && CURRENCY.matcher(currency.asText()).matches()) {
            return currency.asText();
        }
        JsonNode invoiceId = body.get("invoice_id");
        if (invoiceId != null && invoiceId.isTextual()) {
            try {
                Optional<String> invoiceCurrency = jdbc.sql(
                                "SELECT currency FROM invoices WHERE id = ?")
                        .param(UUID.fromString(invoiceId.asText()))
                        .query(String.class)
                        .optional();
                if (invoiceCurrency.isPresent()
                        && CURRENCY.matcher(invoiceCurrency.get()).matches()) {
                    return invoiceCurrency.get();
                }
            } catch (IllegalArgumentException ignored) {
                // Not a UUID: fall through to the unknown-currency sentinel.
            }
        }
        return IdempotencyService.UNKNOWN_CURRENCY;
    }

    public record BackfillResult(long batches, long updated, long unknown, long remainingNull) {
        public boolean complete() {
            return remainingNull == 0;
        }
    }

    public record BatchResult(long scanned, long updated, long unknown) {
    }

    private record LegacyRow(String endpoint, String idempotencyKey, String responseBody) {
    }
}
