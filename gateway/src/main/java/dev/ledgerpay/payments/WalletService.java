package dev.ledgerpay.payments;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.api.WalletRequest;
import dev.ledgerpay.api.WalletResponse;
import dev.ledgerpay.common.ApiException;
import dev.ledgerpay.common.JsonResponse;
import dev.ledgerpay.idempotency.IdempotencyClaim;
import dev.ledgerpay.idempotency.IdempotencyService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class WalletService {

    static final String CREATE_WALLET_ENDPOINT = "POST /v1/wallets";
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final IdempotencyService idempotencyService;
    private final TransactionTemplate transactionTemplate;

    public WalletService(JdbcClient jdbc, ObjectMapper objectMapper,
                         IdempotencyService idempotencyService,
                         PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.idempotencyService = idempotencyService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public JsonResponse createWallet(String idempotencyKey, WalletRequest request) {
        String currency = normalizeCurrency(request);
        String canonicalRequest = writeJson(new WalletRequest(currency));
        IdempotencyClaim claim = idempotencyService.claim(
                CREATE_WALLET_ENDPOINT, idempotencyKey,
                IdempotencyService.requestHash(canonicalRequest), currency);

        if (claim.replayed()) {
            return new JsonResponse(claim.responseStatus(), claim.responseBody());
        }

        try {
            return transactionTemplate.execute(status -> {
                UUID walletId = UUID.randomUUID();
                long accountId = jdbc.sql("""
                                INSERT INTO accounts (code, type)
                                VALUES (?, 'liability')
                                RETURNING id
                                """)
                        .param("wallet:" + walletId)
                        .query(Long.class)
                        .single();
                jdbc.sql("INSERT INTO wallets (id, currency, account_id) VALUES (?, ?, ?)")
                        .params(walletId, currency, accountId)
                        .update();

                String responseBody = writeJson(new WalletResponse(walletId, currency, 0, 0));
                idempotencyService.complete(CREATE_WALLET_ENDPOINT, idempotencyKey,
                        claim.ownerToken(), HttpStatus.CREATED.value(), responseBody);
                return new JsonResponse(HttpStatus.CREATED.value(), responseBody);
            });
        } catch (RuntimeException exception) {
            idempotencyService.release(CREATE_WALLET_ENDPOINT, idempotencyKey, claim.ownerToken());
            throw exception;
        }
    }

    public WalletResponse getWallet(String rawWalletId) {
        UUID walletId = parseUuid(rawWalletId, "wallet id");
        Optional<WalletRow> wallet = jdbc.sql("""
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

        if (wallet.isEmpty()) {
            throw new ApiException("wallet_not_found", HttpStatus.NOT_FOUND, "Unknown wallet: " + walletId);
        }

        WalletRow row = wallet.get();
        long cached = jdbc.sql("""
                        SELECT balance_minor
                        FROM account_balances
                        WHERE account_id = ? AND currency = ?
                        """)
                .params(row.accountId(), row.currency())
                .query(Long.class)
                .optional()
                .orElse(0L);

        long derived = jdbc.sql("""
                        SELECT COALESCE(SUM(CASE
                                   WHEN (a.type = 'asset' AND e.direction = 'DEBIT')
                                     OR (a.type <> 'asset' AND e.direction = 'CREDIT')
                                   THEN e.amount_minor
                                   ELSE -e.amount_minor
                               END), 0)
                        FROM ledger_entries e
                        JOIN accounts a ON a.id = e.account_id
                        WHERE e.account_id = ? AND e.currency = ?
                        """)
                .params(row.accountId(), row.currency())
                .query(Long.class)
                .single();

        if (cached != derived) {
            throw new ApiException("balance_mismatch", HttpStatus.INTERNAL_SERVER_ERROR,
                    "Cached wallet balance does not match ledger entries");
        }

        return new WalletResponse(row.id(), row.currency(), cached, derived);
    }

    private static String normalizeCurrency(WalletRequest request) {
        String currency = request == null || request.currency() == null || request.currency().isBlank()
                ? "USD"
                : request.currency();
        if (!CURRENCY.matcher(currency).matches()) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    "currency must be a 3-letter uppercase code");
        }
        return currency;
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
            throw new IllegalStateException("Could not serialize response", exception);
        }
    }

    private record WalletRow(UUID id, String currency, long accountId) {
    }
}
