package dev.ledgerpay.payments;

import dev.ledgerpay.common.LedgerPayProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

@Service
public class InvoiceService {

    private final JdbcClient jdbc;
    private final LedgerPayProperties properties;

    public InvoiceService(JdbcClient jdbc, LedgerPayProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    public Invoice createOpen(Resource resource) {
        UUID id = UUID.randomUUID();
        Instant expiresAt = Instant.now().plus(properties.getInvoiceTtl());
        jdbc.sql("""
                        INSERT INTO invoices (id, resource_id, amount_minor, currency, status, expires_at)
                        VALUES (?, ?, ?, ?, 'OPEN', ?)
                        """)
                .params(id, resource.id(), resource.amountMinor(), resource.currency(),
                        OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
                .update();
        return new Invoice(id, resource.id(), resource.amountMinor(), resource.currency(),
                "OPEN", expiresAt, null, null);
    }

    public Optional<Invoice> findForUpdate(UUID id) {
        return jdbc.sql("""
                        SELECT id, resource_id, amount_minor, currency, status, expires_at,
                               paid_wallet_id, receipt_expires_at
                        FROM invoices
                        WHERE id = ?
                        FOR UPDATE
                        """)
                .param(id)
                .query((rs, rowNum) -> map(rs))
                .optional();
    }

    private static Invoice map(ResultSet rs) throws SQLException {
        UUID paidWalletId = rs.getObject("paid_wallet_id", UUID.class);
        OffsetDateTime receiptExpiresAt = rs.getObject("receipt_expires_at", OffsetDateTime.class);
        return new Invoice(
                rs.getObject("id", UUID.class),
                rs.getString("resource_id"),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("status"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                paidWalletId,
                receiptExpiresAt == null ? null : receiptExpiresAt.toInstant());
    }
}
