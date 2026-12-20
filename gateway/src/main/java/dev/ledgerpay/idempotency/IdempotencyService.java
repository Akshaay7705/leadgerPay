package dev.ledgerpay.idempotency;

import dev.ledgerpay.common.ApiException;
import dev.ledgerpay.common.LedgerPayProperties;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

@Service
public class IdempotencyService {

    /**
     * ISO 4217 "no currency" sentinel used for endpoints whose request has no currency
     * (for example webhook endpoint registration) and for legacy rows that cannot be derived.
     */
    public static final String UNKNOWN_CURRENCY = "XXX";

    private final JdbcClient jdbc;
    private final LedgerPayProperties properties;
    private volatile Boolean currencyColumnPresent;

    public IdempotencyService(JdbcClient jdbc, LedgerPayProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public IdempotencyClaim claim(String endpoint, String idempotencyKey, String requestHash,
                                  String currency) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException("idempotency_key_required", HttpStatus.BAD_REQUEST,
                    "Idempotency-Key header is required");
        }

        UUID ownerToken = UUID.randomUUID();
        Instant now = Instant.now();
        OffsetDateTime lockedUntil = OffsetDateTime.ofInstant(
                now.plus(properties.getIdempotencyLease()), ZoneOffset.UTC);
        String normalizedCurrency = normalizeCurrency(currency);

        // During the expand phase the application can run against the old schema (no currency
        // column) as well as the expanded schema. Column detection keeps rolling deploys safe;
        // the read flag is added separately in the read-switch step.
        Optional<UUID> inserted;
        if (hasCurrencyColumn()) {
            inserted = jdbc.sql("""
                            INSERT INTO idempotency_keys
                                (endpoint, idempotency_key, request_hash, state, owner_token,
                                 locked_until, currency)
                            VALUES (?, ?, ?, 'IN_PROGRESS', ?, ?, ?)
                            ON CONFLICT (endpoint, idempotency_key) DO NOTHING
                            RETURNING owner_token
                            """)
                    .params(endpoint, idempotencyKey, requestHash, ownerToken, lockedUntil,
                            normalizedCurrency)
                    .query(UUID.class)
                    .optional();
        } else {
            inserted = jdbc.sql("""
                            INSERT INTO idempotency_keys
                                (endpoint, idempotency_key, request_hash, state, owner_token, locked_until)
                            VALUES (?, ?, ?, 'IN_PROGRESS', ?, ?)
                            ON CONFLICT (endpoint, idempotency_key) DO NOTHING
                            RETURNING owner_token
                            """)
                    .params(endpoint, idempotencyKey, requestHash, ownerToken, lockedUntil)
                    .query(UUID.class)
                    .optional();
        }

        if (inserted.isPresent()) {
            return IdempotencyClaim.claimed(ownerToken);
        }

        boolean readCurrency = properties.getIdempotency().isCurrencyReadEnabled()
                && hasCurrencyColumn();
        Optional<StoredKey> existing;
        if (readCurrency) {
            existing = jdbc.sql("""
                            SELECT request_hash, state, owner_token, locked_until, response_status,
                                   response_body, currency
                            FROM idempotency_keys
                            WHERE endpoint = ? AND idempotency_key = ?
                            FOR UPDATE
                            """)
                    .params(endpoint, idempotencyKey)
                    .query((rs, rowNum) -> new StoredKey(
                            rs.getString("request_hash"),
                            rs.getString("state"),
                            rs.getObject("owner_token", UUID.class),
                            rs.getObject("locked_until", OffsetDateTime.class),
                            (Integer) rs.getObject("response_status"),
                            rs.getString("response_body"),
                            rs.getString("currency")))
                    .optional();
        } else {
            existing = jdbc.sql("""
                            SELECT request_hash, state, owner_token, locked_until, response_status, response_body
                            FROM idempotency_keys
                            WHERE endpoint = ? AND idempotency_key = ?
                            FOR UPDATE
                            """)
                    .params(endpoint, idempotencyKey)
                    .query((rs, rowNum) -> new StoredKey(
                            rs.getString("request_hash"),
                            rs.getString("state"),
                            rs.getObject("owner_token", UUID.class),
                            rs.getObject("locked_until", OffsetDateTime.class),
                            (Integer) rs.getObject("response_status"),
                            rs.getString("response_body"),
                            null))
                    .optional();
        }

        if (existing.isEmpty()) {
            throw new ApiException("idempotency_in_progress", HttpStatus.CONFLICT,
                    "Idempotency key is in progress; retry the request");
        }

        StoredKey stored = existing.get();
        if (!stored.requestHash().equals(requestHash)) {
            throw new ApiException("idempotency_key_conflict", HttpStatus.UNPROCESSABLE_ENTITY,
                    "Idempotency-Key was already used with a different request body");
        }
        if (readCurrency
                && stored.currency() != null
                && !UNKNOWN_CURRENCY.equals(stored.currency())
                && !stored.currency().equals(normalizedCurrency)) {
            throw new ApiException("idempotency_key_conflict", HttpStatus.UNPROCESSABLE_ENTITY,
                    "Idempotency-Key was already used with a different currency");
        }
        if ("COMPLETED".equals(stored.state())) {
            return IdempotencyClaim.replayed(stored.responseStatus(), stored.responseBody());
        }
        if (stored.lockedUntil().isAfter(OffsetDateTime.ofInstant(now, ZoneOffset.UTC))) {
            throw new ApiException("idempotency_in_progress", HttpStatus.CONFLICT,
                    "Idempotency key is in progress; retry the request");
        }

        if (hasCurrencyColumn()) {
            jdbc.sql("""
                            UPDATE idempotency_keys
                            SET owner_token = ?,
                                locked_until = ?,
                                currency = CASE WHEN currency IS NULL THEN ? ELSE currency END
                            WHERE endpoint = ? AND idempotency_key = ?
                            """)
                    .params(ownerToken, lockedUntil, normalizedCurrency, endpoint, idempotencyKey)
                    .update();
        } else {
            jdbc.sql("""
                            UPDATE idempotency_keys
                            SET owner_token = ?, locked_until = ?
                            WHERE endpoint = ? AND idempotency_key = ?
                            """)
                    .params(ownerToken, lockedUntil, endpoint, idempotencyKey)
                    .update();
        }
        return IdempotencyClaim.claimed(ownerToken);
    }

    /**
     * The expand migration adds the nullable currency column; older schemas do not have it.
     * Cache the answer after the first check so hot paths do not query metadata every time.
     */
    private boolean hasCurrencyColumn() {
        Boolean present = currencyColumnPresent;
        if (present == null) {
            present = jdbc.sql("""
                            SELECT count(*)
                            FROM information_schema.columns
                            WHERE table_schema = current_schema()
                              AND table_name = 'idempotency_keys'
                              AND column_name = 'currency'
                            """)
                    .query(Long.class)
                    .single() > 0;
            currencyColumnPresent = present;
        }
        return present;
    }

    private static String normalizeCurrency(String currency) {
        if (currency == null || currency.isBlank()) {
            return UNKNOWN_CURRENCY;
        }
        return currency;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(String endpoint, String idempotencyKey, UUID ownerToken,
                         int responseStatus, String responseBody) {
        int updated = jdbc.sql("""
                        UPDATE idempotency_keys
                        SET state = 'COMPLETED',
                            response_status = ?,
                            response_body = ?,
                            completed_at = now()
                        WHERE endpoint = ?
                          AND idempotency_key = ?
                          AND owner_token = ?
                          AND state = 'IN_PROGRESS'
                        """)
                .params(responseStatus, responseBody, endpoint, idempotencyKey, ownerToken)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("Idempotency claim was lost for " + endpoint);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void release(String endpoint, String idempotencyKey, UUID ownerToken) {
        jdbc.sql("""
                        DELETE FROM idempotency_keys
                        WHERE endpoint = ?
                          AND idempotency_key = ?
                          AND owner_token = ?
                          AND state = 'IN_PROGRESS'
                        """)
                .params(endpoint, idempotencyKey, ownerToken)
                .update();
    }

    public static String requestHash(String canonicalRequest) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalRequest.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }

    private record StoredKey(
            String requestHash,
            String state,
            UUID ownerToken,
            OffsetDateTime lockedUntil,
            Integer responseStatus,
            String responseBody,
            String currency) {
    }
}
