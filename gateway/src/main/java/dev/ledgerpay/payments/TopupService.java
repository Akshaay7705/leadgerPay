package dev.ledgerpay.payments;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.api.TopupRequest;
import dev.ledgerpay.api.TopupResponse;
import dev.ledgerpay.common.ApiException;
import dev.ledgerpay.common.JsonResponse;
import dev.ledgerpay.idempotency.IdempotencyClaim;
import dev.ledgerpay.idempotency.IdempotencyService;
import dev.ledgerpay.ledger.Direction;
import dev.ledgerpay.ledger.LedgerService;
import dev.ledgerpay.ledger.Posting;
import dev.ledgerpay.outbox.OutboxService;
import dev.ledgerpay.provider.ChargeResult;
import dev.ledgerpay.provider.PaymentProvider;
import dev.ledgerpay.provider.PaymentProviderException;
import dev.ledgerpay.provider.ProviderCharge;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class TopupService {

    static final String TOPUP_ENDPOINT = "POST /v1/wallets/{id}/topups";
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final IdempotencyService idempotencyService;
    private final LedgerService ledgerService;
    private final PaymentProvider paymentProvider;
    private final OutboxService outboxService;
    private final TransactionTemplate transactionTemplate;

    public TopupService(JdbcClient jdbc,
                        ObjectMapper objectMapper,
                        IdempotencyService idempotencyService,
                        LedgerService ledgerService,
                        PaymentProvider paymentProvider,
                        OutboxService outboxService,
                        PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.idempotencyService = idempotencyService;
        this.ledgerService = ledgerService;
        this.paymentProvider = paymentProvider;
        this.outboxService = outboxService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public JsonResponse createTopup(String rawWalletId, String idempotencyKey, TopupRequest request) {
        UUID walletId = parseUuid(rawWalletId, "wallet id");
        validateRequest(request);
        long amountMinor = request.amountMinor();
        String currency = request.currency();

        String canonicalRequest = writeJson(new TopupCanonicalRequest(
                walletId.toString(), amountMinor, currency));
        IdempotencyClaim claim = idempotencyService.claim(
                TOPUP_ENDPOINT, idempotencyKey,
                IdempotencyService.requestHash(canonicalRequest), currency);
        if (claim.replayed()) {
            return new JsonResponse(claim.responseStatus(), claim.responseBody());
        }

        UUID topupId = UUID.randomUUID();
        try {
            WalletRow wallet = findWallet(walletId)
                    .orElseThrow(() -> new ApiException("wallet_not_found", HttpStatus.NOT_FOUND,
                            "Unknown wallet: " + walletId));
            if (!wallet.currency().equals(currency)) {
                throw new ApiException("currency_mismatch", HttpStatus.CONFLICT,
                        "Wallet currency does not match top-up currency");
            }
            insertPending(topupId, walletId, amountMinor, currency);
        } catch (RuntimeException exception) {
            idempotencyService.release(TOPUP_ENDPOINT, idempotencyKey, claim.ownerToken());
            throw exception;
        }

        ChargeResult result;
        try {
            result = paymentProvider.charge(topupId, amountMinor, currency, idempotencyKey);
        } catch (PaymentProviderException exception) {
            failAndRelease(topupId, idempotencyKey, claim.ownerToken(), exception.code());
            throw providerError(exception);
        } catch (RuntimeException exception) {
            failAndRelease(topupId, idempotencyKey, claim.ownerToken(), "provider_error");
            throw new ApiException("provider_error", HttpStatus.BAD_GATEWAY,
                    "Payment provider failed");
        }

        if (result == null || !result.succeeded()) {
            String code = result == null ? "unknown" : result.failureCode();
            failAndRelease(topupId, idempotencyKey, claim.ownerToken(), code);
            throw new ApiException("topup_declined", HttpStatus.PAYMENT_REQUIRED,
                    "Payment provider declined the top-up (" + code + ")");
        }

        String providerChargeId = result.providerChargeId();
        // If any step below fails, the topup stays PENDING and no ledger entry is committed.
        // Reconciliation will find the provider charge and call recoverCharge.
        return transactionTemplate.execute(status -> {
            TopupRow topup = lockTopup(topupId)
                    .orElseThrow(() -> new IllegalStateException("Topup disappeared: " + topupId));
            if (!"PENDING".equals(topup.status())) {
                throw new IllegalStateException("Topup " + topupId + " is " + topup.status());
            }
            creditWallet(topup, providerChargeId);
            updateTopupCompleted(topupId, providerChargeId);
            enqueueCompleted(topup, providerChargeId);

            String responseBody = writeJson(new TopupResponse(
                    topup.id(), topup.walletId(), topup.amountMinor(), topup.currency(),
                    "COMPLETED", providerChargeId));
            idempotencyService.complete(TOPUP_ENDPOINT, idempotencyKey, claim.ownerToken(),
                    HttpStatus.CREATED.value(), responseBody);
            return new JsonResponse(HttpStatus.CREATED.value(), responseBody);
        });
    }

    /**
     * Applies a provider charge that was found by listing provider charges, for example after
     * the provider succeeded but our final database transaction failed or timed out. Phase 6
     * reconciliation calls this method. It is idempotent because the topup row is locked and
     * the ledger business key is {@code topup:<provider_charge_id>}.
     */
    public void recoverCharge(ProviderCharge charge) {
        if (charge == null || !charge.succeeded()) {
            throw new IllegalArgumentException("Only a succeeded provider charge can be recovered");
        }
        transactionTemplate.executeWithoutResult(status -> {
            TopupRow topup = lockTopup(charge.topupId())
                    .orElseThrow(() -> new IllegalStateException(
                            "No topup row exists for provider charge " + charge.providerChargeId()));
            if ("COMPLETED".equals(topup.status())) {
                if (Objects.equals(topup.providerChargeId(), charge.providerChargeId())) {
                    // Usually already posted. Calling creditWallet again is still safe because
                    // the ledger business key topup:<provider_charge_id> is unique; it also
                    // repairs the case where the top-up was marked COMPLETED without its ledger row.
                    creditWallet(topup, charge.providerChargeId());
                    return;
                }
                throw new IllegalStateException("Topup " + topup.id()
                        + " was already completed with a different provider charge");
            }
            if (topup.amountMinor() != charge.amountMinor()
                    || !topup.currency().equals(charge.currency())) {
                throw new IllegalStateException("Provider charge does not match topup " + topup.id());
            }
            creditWallet(topup, charge.providerChargeId());
            updateTopupCompleted(topup.id(), charge.providerChargeId());
            enqueueCompleted(topup, charge.providerChargeId());
        });
    }

    private void validateRequest(TopupRequest request) {
        if (request == null || request.amountMinor() <= 0) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    "amount_minor must be positive");
        }
        if (request.currency() == null || !CURRENCY.matcher(request.currency()).matches()) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    "currency must be a 3-letter uppercase code");
        }
    }

    private void insertPending(UUID topupId, UUID walletId, long amountMinor, String currency) {
        jdbc.sql("""
                        INSERT INTO topups (id, wallet_id, amount_minor, currency, status)
                        VALUES (?, ?, ?, ?, 'PENDING')
                        """)
                .params(topupId, walletId, amountMinor, currency)
                .update();
    }

    private void failAndRelease(UUID topupId, String idempotencyKey, UUID ownerToken, String failureCode) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                TopupRow topup = lockTopup(topupId).orElse(null);
                if (topup == null || !"PENDING".equals(topup.status())) {
                    return;
                }
                jdbc.sql("""
                                UPDATE topups
                                SET status = 'FAILED', updated_at = now()
                                WHERE id = ? AND status = 'PENDING'
                                """)
                        .param(topupId)
                        .update();
                outboxService.enqueue("topup.failed", topup.walletId().toString(),
                        Map.<String, Object>of(
                                "topup_id", topup.id().toString(),
                                "wallet_id", topup.walletId().toString(),
                                "amount_minor", topup.amountMinor(),
                                "currency", topup.currency(),
                                "failure_code", failureCode == null ? "unknown" : failureCode));
            });
        } finally {
            idempotencyService.release(TOPUP_ENDPOINT, idempotencyKey, ownerToken);
        }
    }

    private void enqueueCompleted(TopupRow topup, String providerChargeId) {
        outboxService.enqueue("topup.completed", topup.walletId().toString(),
                Map.<String, Object>of(
                        "topup_id", topup.id().toString(),
                        "wallet_id", topup.walletId().toString(),
                        "amount_minor", topup.amountMinor(),
                        "currency", topup.currency(),
                        "provider_charge_id", providerChargeId));
    }

    private ApiException providerError(PaymentProviderException exception) {
        if ("provider_timeout".equals(exception.code())) {
            return new ApiException("provider_timeout", HttpStatus.GATEWAY_TIMEOUT,
                    exception.getMessage());
        }
        return new ApiException("provider_error", HttpStatus.BAD_GATEWAY,
                exception.getMessage() == null ? "Payment provider failed" : exception.getMessage());
    }

    private void creditWallet(TopupRow topup, String providerChargeId) {
        WalletRow wallet = findWallet(topup.walletId())
                .orElseThrow(() -> new IllegalStateException("Wallet disappeared: " + topup.walletId()));
        if (!wallet.currency().equals(topup.currency())) {
            throw new IllegalStateException("Wallet currency does not match topup " + topup.id());
        }
        long clearingAccountId = jdbc.sql("SELECT id FROM accounts WHERE code = 'stripe_clearing'")
                .query(Long.class)
                .single();
        ledgerService.post("topup:" + providerChargeId, "TOPUP", List.of(
                new Posting(clearingAccountId, Direction.DEBIT, topup.amountMinor(), topup.currency()),
                new Posting(wallet.accountId(), Direction.CREDIT, topup.amountMinor(), topup.currency())));
    }

    private void updateTopupCompleted(UUID topupId, String providerChargeId) {
        jdbc.sql("""
                        UPDATE topups
                        SET status = 'COMPLETED',
                            provider_charge_id = ?,
                            updated_at = now()
                        WHERE id = ?
                        """)
                .params(providerChargeId, topupId)
                .update();
    }

    private Optional<TopupRow> lockTopup(UUID topupId) {
        return jdbc.sql("""
                        SELECT id, wallet_id, amount_minor, currency, status, provider_charge_id
                        FROM topups
                        WHERE id = ?
                        FOR UPDATE
                        """)
                .param(topupId)
                .query((rs, rowNum) -> mapTopup(rs))
                .optional();
    }

    private Optional<WalletRow> findWallet(UUID walletId) {
        return jdbc.sql("""
                        SELECT id, currency, account_id
                        FROM wallets
                        WHERE id = ?
                        """)
                .param(walletId)
                .query((rs, rowNum) -> new WalletRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("currency"),
                        rs.getLong("account_id")))
                .optional();
    }

    private static TopupRow mapTopup(ResultSet rs) throws SQLException {
        return new TopupRow(
                rs.getObject("id", UUID.class),
                rs.getObject("wallet_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("status"),
                rs.getString("provider_charge_id"));
    }

    private static UUID parseUuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException exception) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST, field + " must be a UUID");
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize JSON", exception);
        }
    }

    private record TopupCanonicalRequest(String walletId, long amountMinor, String currency) {
    }

    private record TopupRow(
            UUID id,
            UUID walletId,
            long amountMinor,
            String currency,
            String status,
            String providerChargeId) {
    }

    private record WalletRow(UUID id, String currency, long accountId) {
    }
}
