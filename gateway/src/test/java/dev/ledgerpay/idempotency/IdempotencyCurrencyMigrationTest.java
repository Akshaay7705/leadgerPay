package dev.ledgerpay.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.common.ApiException;
import dev.ledgerpay.common.LedgerPayProperties;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs the application code for each expand/contract step against the schema from the step
 * before and the step after, proving that a rolling deploy is safe in both directions.
 *
 * <p>Schemas: V8 baseline, V9 expanded (nullable currency), V10 contracted (NOT NULL).
 */
class IdempotencyCurrencyMigrationTest {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    DataSource dataSource;
    JdbcClient jdbc;

    @BeforeEach
    void resetDatabase() throws Exception {
        dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        jdbc = JdbcClient.create(dataSource);
    }

    @Test
    void expandWriteCodeWorksAgainstBaselineAndContractedSchemas() {
        // App step 1 (expand) against schema N-1 = V8 (no currency column at all).
        migrateTo("8");
        IdempotencyService onBaseline = service(false);
        IdempotencyClaim claimed = onBaseline.claim("POST /v1/wallets", "key-v8", "hash", "USD");
        assertThat(claimed.replayed()).isFalse();
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = 'key-v8'")
                .query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM information_schema.columns
                        WHERE table_name = 'idempotency_keys' AND column_name = 'currency'
                        """)
                .query(Long.class).single()).isZero();

        // App step 1 against expanded schema V9.
        resetDatabaseQuietly();
        migrateTo("9");
        service(false).claim("POST /v1/wallets", "key-v9", "hash", "USD");
        assertThat(currencyOf("key-v9")).isEqualTo("USD");

        // App step 1 against schema N+1 = V10 (NOT NULL currency): the write includes it.
        resetDatabaseQuietly();
        migrateTo("10");
        service(false).claim("POST /v1/wallets", "key-v10", "hash", "USD");
        assertThat(currencyOf("key-v10")).isEqualTo("USD");
    }

    @Test
    void readSwitchCodeWorksAgainstExpandedAndContractedSchemas() {
        // App step 3 (read switch) against schema N-1 = V9. Legacy rows may still have NULL
        // currency; reading them must not break replay.
        migrateTo("9");
        insertCompletedRow("legacy-null", null, "hash");
        IdempotencyClaim replayNull = service(true)
                .claim("POST /v1/wallets", "legacy-null", "hash", "USD");
        assertThat(replayNull.replayed()).isTrue();

        insertCompletedRow("legacy-eur", "EUR", "hash");
        // With the flag on, a known currency mismatch is a conflict.
        assertThatThrownBy(() -> service(true).claim("POST /v1/wallets", "legacy-eur", "hash", "USD"))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException api = (ApiException) error;
                    assertThat(api.code()).isEqualTo("idempotency_key_conflict");
                    assertThat(api.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                });
        // With the flag off, the old read path still works (rollback safety).
        assertThat(service(false).claim("POST /v1/wallets", "legacy-eur", "hash", "USD").replayed())
                .isTrue();

        // App step 3 against schema N+1 = V10: read currency and validate it.
        resetDatabaseQuietly();
        migrateTo("10");
        insertCompletedRow("v10-usd", "USD", "hash");
        assertThat(service(true).claim("POST /v1/wallets", "v10-usd", "hash", "USD").replayed())
                .isTrue();
        assertThatThrownBy(() -> service(true).claim("POST /v1/wallets", "v10-usd", "hash", "EUR"))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> assertThat(((ApiException) error).code())
                        .isEqualTo("idempotency_key_conflict"));
    }

    @Test
    void backfillIsBatchedResumableAndIdempotent() {
        migrateTo("9");
        insertCompletedRow("wallet-row", null,
                "{\"wallet_id\":\"" + UUID.randomUUID() + "\",\"currency\":\"USD\"}");
        insertCompletedRow("topup-row", null, "{\"currency\":\"EUR\"}");
        UUID invoiceId = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO invoices (id, resource_id, amount_minor, currency, status, expires_at)
                        VALUES (?, 'report', 200, 'GBP', 'OPEN', now() + interval '1 hour')
                        """)
                .param(invoiceId).update();
        insertCompletedRow("payment-row", null,
                "{\"receipt\":\"r\",\"invoice_id\":\"" + invoiceId + "\"}");
        insertCompletedRow("hook-row", null,
                "{\"endpoint_id\":\"" + UUID.randomUUID() + "\",\"url\":\"http://localhost/hooks\"}");
        insertInProgressRow("progress-row");

        IdempotencyCurrencyBackfill backfill = backfill();
        // First batch commits only two rows; simulate a crash/restart by constructing a new job.
        IdempotencyCurrencyBackfill.BatchResult first = backfill.runBatch(2);
        assertThat(first.scanned()).isEqualTo(2);
        assertThat(first.updated()).isEqualTo(2);
        assertThat(first.unknown()).isEqualTo(1);
        assertThat(backfill.countUnbackfilled()).isEqualTo(3);

        IdempotencyCurrencyBackfill resumed = backfill();
        IdempotencyCurrencyBackfill.BackfillResult result = resumed.run(2);
        assertThat(result.updated()).isEqualTo(3);
        assertThat(result.unknown()).isEqualTo(1);
        assertThat(result.remainingNull()).isZero();
        assertThat(result.complete()).isTrue();

        assertThat(currencyOf("wallet-row")).isEqualTo("USD");
        assertThat(currencyOf("topup-row")).isEqualTo("EUR");
        assertThat(currencyOf("payment-row")).isEqualTo("GBP");
        assertThat(currencyOf("hook-row")).isEqualTo(IdempotencyService.UNKNOWN_CURRENCY);
        assertThat(currencyOf("progress-row")).isEqualTo(IdempotencyService.UNKNOWN_CURRENCY);
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys")
                .query(Long.class).single()).isEqualTo(5);

        // Re-running changes nothing.
        IdempotencyCurrencyBackfill.BackfillResult again = resumed.run(2);
        assertThat(again.updated()).isZero();
        assertThat(again.batches()).isZero();
        assertThat(again.remainingNull()).isZero();
    }

    @Test
    void contractRefusesToRunBeforeBackfillAndWorksAfter() throws Exception {
        migrateTo("9");
        insertCompletedRow("needs-backfill", null, "{\"currency\":\"USD\"}");

        assertThatThrownBy(() -> migrateTo("10"))
                .hasMessageContaining("backfill");

        assertThat(backfill().run(10).complete()).isTrue();
        migrateTo("10");
        assertThat(jdbc.sql("""
                        SELECT is_nullable
                        FROM information_schema.columns
                        WHERE table_name = 'idempotency_keys' AND column_name = 'currency'
                        """)
                .query(String.class).single()).isEqualTo("NO");
        assertThat(currencyOf("needs-backfill")).isEqualTo("USD");
    }

    private IdempotencyService service(boolean readCurrency) {
        LedgerPayProperties properties = new LedgerPayProperties();
        properties.setIdempotencyLease(Duration.ofSeconds(30));
        properties.getIdempotency().setCurrencyReadEnabled(readCurrency);
        return new IdempotencyService(jdbc, properties);
    }

    private IdempotencyCurrencyBackfill backfill() {
        return new IdempotencyCurrencyBackfill(
                jdbc, new ObjectMapper(), new DataSourceTransactionManager(dataSource));
    }

    private void migrateTo(String version) {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(version))
                .load()
                .migrate();
    }

    private void insertCompletedRow(String key, String currency, String responseBody) {
        if (currency == null) {
            jdbc.sql("""
                            INSERT INTO idempotency_keys
                                (endpoint, idempotency_key, request_hash, state, owner_token,
                                 locked_until, response_status, response_body)
                            VALUES ('POST /v1/wallets', ?, ?, 'COMPLETED', ?, now(), 201, ?)
                            """)
                    .params(key, "hash", UUID.randomUUID(), responseBody)
                    .update();
        } else {
            jdbc.sql("""
                            INSERT INTO idempotency_keys
                                (endpoint, idempotency_key, request_hash, state, owner_token,
                                 locked_until, response_status, response_body, currency)
                            VALUES ('POST /v1/wallets', ?, ?, 'COMPLETED', ?, now(), 201, ?, ?)
                            """)
                    .params(key, "hash", UUID.randomUUID(), responseBody, currency)
                    .update();
        }
    }

    private void insertInProgressRow(String key) {
        jdbc.sql("""
                        INSERT INTO idempotency_keys
                            (endpoint, idempotency_key, request_hash, state, owner_token,
                             locked_until)
                        VALUES ('POST /v1/wallets', ?, 'hash', 'IN_PROGRESS', ?, ?)
                        """)
                .params(key, UUID.randomUUID(),
                        OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(5))
                .update();
    }

    private String currencyOf(String key) {
        return jdbc.sql("SELECT currency FROM idempotency_keys WHERE idempotency_key = ?")
                .param(key)
                .query(String.class)
                .single();
    }

    private void resetDatabaseQuietly() {
        try {
            resetDatabase();
        } catch (Exception exception) {
            throw new RuntimeException(exception);
        }
    }
}
