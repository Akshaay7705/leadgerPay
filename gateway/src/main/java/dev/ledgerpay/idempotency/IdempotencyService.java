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

    private final JdbcClient jdbc;
    private final LedgerPayProperties properties;

    public IdempotencyService(JdbcClient jdbc, LedgerPayProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public IdempotencyClaim claim(String endpoint, String idempotencyKey, String requestHash) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException("idempotency_key_required", HttpStatus.BAD_REQUEST,
                    "Idempotency-Key header is required");
        }

        UUID ownerToken = UUID.randomUUID();
        Instant now = Instant.now();
        OffsetDateTime lockedUntil = OffsetDateTime.ofInstant(
                now.plus(properties.getIdempotencyLease()), ZoneOffset.UTC);

        Optional<UUID> inserted = jdbc.sql("""
                        INSERT INTO idempotency_keys
                            (endpoint, idempotency_key, request_hash, state, owner_token, locked_until)
                        VALUES (?, ?, ?, 'IN_PROGRESS', ?, ?)
                        ON CONFLICT (endpoint, idempotency_key) DO NOTHING
                        RETURNING owner_token
                        """)
                .params(endpoint, idempotencyKey, requestHash, ownerToken, lockedUntil)
                .query(UUID.class)
                .optional();

        if (inserted.isPresent()) {
            return IdempotencyClaim.claimed(ownerToken);
        }

        Optional<StoredKey> existing = jdbc.sql("""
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
                        rs.getString("response_body")))
                .optional();

        if (existing.isEmpty()) {
            throw new ApiException("idempotency_in_progress", HttpStatus.CONFLICT,
                    "Idempotency key is in progress; retry the request");
        }

        StoredKey stored = existing.get();
        if (!stored.requestHash().equals(requestHash)) {
            throw new ApiException("idempotency_key_conflict", HttpStatus.UNPROCESSABLE_ENTITY,
                    "Idempotency-Key was already used with a different request body");
        }
        if ("COMPLETED".equals(stored.state())) {
            return IdempotencyClaim.replayed(stored.responseStatus(), stored.responseBody());
        }
        if (stored.lockedUntil().isAfter(OffsetDateTime.ofInstant(now, ZoneOffset.UTC))) {
            throw new ApiException("idempotency_in_progress", HttpStatus.CONFLICT,
                    "Idempotency key is in progress; retry the request");
        }

        jdbc.sql("""
                        UPDATE idempotency_keys
                        SET owner_token = ?, locked_until = ?
                        WHERE endpoint = ? AND idempotency_key = ?
                        """)
                .params(ownerToken, lockedUntil, endpoint, idempotencyKey)
                .update();
        return IdempotencyClaim.claimed(ownerToken);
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
            String responseBody) {
    }
}
