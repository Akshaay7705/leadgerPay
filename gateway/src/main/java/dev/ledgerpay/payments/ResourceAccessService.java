package dev.ledgerpay.payments;

import dev.ledgerpay.api.PaymentRequiredResponse;
import dev.ledgerpay.api.ResourceResponse;
import dev.ledgerpay.common.LedgerPayProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;

@Service
public class ResourceAccessService {

    private static final String PAYMENT_AUTHORIZATION_PREFIX = "Payment ";

    private final JdbcClient jdbc;
    private final ResourceCatalog resourceCatalog;
    private final ReceiptService receiptService;
    private final InvoiceService invoiceService;
    private final LedgerPayProperties properties;
    private final TransactionTemplate transactionTemplate;

    public ResourceAccessService(JdbcClient jdbc, ResourceCatalog resourceCatalog,
                                 ReceiptService receiptService, InvoiceService invoiceService,
                                 LedgerPayProperties properties,
                                 PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.resourceCatalog = resourceCatalog;
        this.receiptService = receiptService;
        this.invoiceService = invoiceService;
        this.properties = properties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public AccessResult access(String resourceId, String authorizationHeader) {
        Resource resource = resourceCatalog.get(resourceId);
        String token = extractToken(authorizationHeader);

        if (token != null) {
            Optional<ReceiptService.ReceiptPayload> payload = receiptService.verify(token);
            if (payload.isPresent() && payload.get().resourceId().equals(resource.id())) {
                Optional<ResourceResponse> granted = transactionTemplate.execute(
                        status -> tryGrant(payload.get(), resource));
                if (granted != null && granted.isPresent()) {
                    return new AccessResult(granted.get(), null);
                }
            }
        }

        Invoice invoice = invoiceService.createOpen(resource);
        return new AccessResult(null, new PaymentRequiredResponse(
                invoice.id(),
                invoice.amountMinor(),
                invoice.currency(),
                properties.getPayUrl(),
                invoice.expiresAt()));
    }

    private Optional<ResourceResponse> tryGrant(ReceiptService.ReceiptPayload payload, Resource resource) {
        Optional<Invoice> found = invoiceService.findForUpdate(payload.invoiceId());
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Invoice invoice = found.get();
        if (!invoice.resourceId().equals(resource.id())) {
            return Optional.empty();
        }

        if ("PAID".equals(invoice.status())) {
            if (!resource.reusable()) {
                jdbc.sql("""
                                UPDATE invoices
                                SET status = 'CONSUMED', consumed_at = now()
                                WHERE id = ?
                                """)
                        .param(invoice.id())
                        .update();
            }
            return Optional.of(new ResourceResponse(resource.id(), resource.content()));
        }

        if ("CONSUMED".equals(invoice.status()) && resource.reusable()) {
            return Optional.of(new ResourceResponse(resource.id(), resource.content()));
        }

        return Optional.empty();
    }

    private static String extractToken(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith(PAYMENT_AUTHORIZATION_PREFIX)) {
            return null;
        }
        String token = authorizationHeader.substring(PAYMENT_AUTHORIZATION_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }
}
