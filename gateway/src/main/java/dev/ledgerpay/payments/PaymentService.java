package dev.ledgerpay.payments;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.api.PaymentRequest;
import dev.ledgerpay.api.PaymentResponse;
import dev.ledgerpay.common.ApiException;
import dev.ledgerpay.common.JsonResponse;
import dev.ledgerpay.common.LedgerPayProperties;
import dev.ledgerpay.idempotency.IdempotencyClaim;
import dev.ledgerpay.idempotency.IdempotencyService;
import dev.ledgerpay.ledger.Direction;
import dev.ledgerpay.ledger.InsufficientFundsException;
import dev.ledgerpay.ledger.LedgerService;
import dev.ledgerpay.ledger.Posting;
import dev.ledgerpay.outbox.OutboxService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class PaymentService {

    static final String PAY_ENDPOINT = "POST /v1/payments";

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final IdempotencyService idempotencyService;
    private final LedgerService ledgerService;
    private final ReceiptService receiptService;
    private final InvoiceService invoiceService;
    private final OutboxService outboxService;
    private final LedgerPayProperties properties;
    private final TransactionTemplate transactionTemplate;

    public PaymentService(JdbcClient jdbc, ObjectMapper objectMapper,
                          IdempotencyService idempotencyService,
                          LedgerService ledgerService,
                          ReceiptService receiptService,
                          InvoiceService invoiceService,
                          OutboxService outboxService,
                          LedgerPayProperties properties,
                          PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.idempotencyService = idempotencyService;
        this.ledgerService = ledgerService;
        this.receiptService = receiptService;
        this.invoiceService = invoiceService;
        this.outboxService = outboxService;
        this.properties = properties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public JsonResponse pay(String idempotencyKey, PaymentRequest request) {
        if (request == null || isBlank(request.invoiceId()) || isBlank(request.walletId())) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    "invoice_id and wallet_id are required");
        }
        UUID invoiceId = parseUuid(request.invoiceId(), "invoice_id");
        UUID walletId = parseUuid(request.walletId(), "wallet_id");
        String canonicalRequest = writeJson(new PaymentRequest(invoiceId.toString(), walletId.toString()));
        String currency = findInvoiceCurrency(invoiceId).orElse(IdempotencyService.UNKNOWN_CURRENCY);
        IdempotencyClaim claim = idempotencyService.claim(
                PAY_ENDPOINT, idempotencyKey,
                IdempotencyService.requestHash(canonicalRequest), currency);

        if (claim.replayed()) {
            return new JsonResponse(claim.responseStatus(), claim.responseBody());
        }

        try {
            return transactionTemplate.execute(status ->
                    executePayment(invoiceId, walletId, idempotencyKey, claim.ownerToken()));
        } catch (RuntimeException exception) {
            idempotencyService.release(PAY_ENDPOINT, idempotencyKey, claim.ownerToken());
            throw exception;
        }
    }

    private JsonResponse executePayment(UUID invoiceId, UUID walletId,
                                        String idempotencyKey, UUID ownerToken) {
        Invoice invoice = invoiceService.findForUpdate(invoiceId)
                .orElseThrow(() -> new ApiException("invoice_not_found", HttpStatus.NOT_FOUND,
                        "Unknown invoice: " + invoiceId));
        Instant now = Instant.now();

        if ("OPEN".equals(invoice.status())) {
            if (!now.isBefore(invoice.expiresAt())) {
                throw new ApiException("invoice_expired", HttpStatus.GONE, "Invoice has expired");
            }
            WalletRow wallet = findWallet(walletId)
                    .orElseThrow(() -> new ApiException("wallet_not_found", HttpStatus.NOT_FOUND,
                            "Unknown wallet: " + walletId));
            if (!wallet.currency().equals(invoice.currency())) {
                throw new ApiException("currency_mismatch", HttpStatus.CONFLICT,
                        "Wallet currency does not match invoice currency");
            }

            postPayment(invoice, wallet);

            Instant receiptExpiresAt = Instant.now().plus(properties.getReceiptTtl())
                    .truncatedTo(ChronoUnit.SECONDS);
            jdbc.sql("""
                            UPDATE invoices
                            SET status = 'PAID',
                                paid_wallet_id = ?,
                                paid_at = now(),
                                receipt_expires_at = ?
                            WHERE id = ?
                            """)
                    .params(walletId, OffsetDateTime.ofInstant(receiptExpiresAt, ZoneOffset.UTC), invoiceId)
                    .update();

            // Same database transaction as the ledger posting and invoice update.
            outboxService.enqueue("payment.succeeded", walletId.toString(), Map.of(
                    "invoice_id", invoiceId.toString(),
                    "wallet_id", walletId.toString(),
                    "resource_id", invoice.resourceId(),
                    "amount_minor", invoice.amountMinor(),
                    "currency", invoice.currency()));

            PaymentResponse response = new PaymentResponse(
                    receiptService.issue(invoiceId, invoice.resourceId(), receiptExpiresAt),
                    invoiceId,
                    receiptExpiresAt);
            String responseBody = writeJson(response);
            idempotencyService.complete(PAY_ENDPOINT, idempotencyKey, ownerToken,
                    HttpStatus.CREATED.value(), responseBody);
            return new JsonResponse(HttpStatus.CREATED.value(), responseBody);
        }

        if ("PAID".equals(invoice.status())
                && walletId.equals(invoice.paidWalletId())
                && invoice.receiptExpiresAt() != null
                && invoice.receiptExpiresAt().isAfter(now)) {
            WalletRow wallet = findWallet(walletId)
                    .orElseThrow(() -> new ApiException("wallet_not_found", HttpStatus.NOT_FOUND,
                            "Unknown wallet: " + walletId));
            // Same business key: LedgerService returns the existing transaction without posting again.
            postPayment(invoice, wallet);

            PaymentResponse response = new PaymentResponse(
                    receiptService.issue(invoiceId, invoice.resourceId(), invoice.receiptExpiresAt()),
                    invoiceId,
                    invoice.receiptExpiresAt());
            String responseBody = writeJson(response);
            idempotencyService.complete(PAY_ENDPOINT, idempotencyKey, ownerToken,
                    HttpStatus.OK.value(), responseBody);
            return new JsonResponse(HttpStatus.OK.value(), responseBody);
        }

        throw new ApiException("invoice_already_paid", HttpStatus.CONFLICT,
                "Invoice has already been paid or consumed");
    }

    private void postPayment(Invoice invoice, WalletRow wallet) {
        long revenueAccountId = jdbc.sql("SELECT id FROM accounts WHERE code = 'revenue'")
                .query(Long.class)
                .single();
        try {
            ledgerService.post("payment:" + invoice.id(), "PAYMENT", List.of(
                    new Posting(wallet.accountId(), Direction.DEBIT, invoice.amountMinor(), invoice.currency()),
                    new Posting(revenueAccountId, Direction.CREDIT, invoice.amountMinor(), invoice.currency())));
        } catch (InsufficientFundsException exception) {
            throw new ApiException("insufficient_funds", HttpStatus.CONFLICT,
                    "Wallet has insufficient funds for this payment");
        }
    }

    private Optional<String> findInvoiceCurrency(UUID invoiceId) {
        return jdbc.sql("SELECT currency FROM invoices WHERE id = ?")
                .param(invoiceId)
                .query(String.class)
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

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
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
