package dev.ledgerpay.api;

import dev.ledgerpay.common.ApiException;
import dev.ledgerpay.common.UnauthorizedException;
import dev.ledgerpay.ledger.InvariantService;
import dev.ledgerpay.reconciliation.ReconciliationReport;
import dev.ledgerpay.reconciliation.ReconciliationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

@RestController
public class AdminController {

    private final InvariantService invariantService;
    private final ReconciliationService reconciliationService;
    private final byte[] adminToken;

    public AdminController(InvariantService invariantService,
                           ReconciliationService reconciliationService,
                           @Value("${ledgerpay.admin-token}") String adminToken) {
        if (adminToken == null || adminToken.isBlank()) {
            throw new IllegalStateException("ledgerpay.admin-token must be set");
        }
        this.invariantService = invariantService;
        this.reconciliationService = reconciliationService;
        this.adminToken = adminToken.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/admin/invariants")
    public InvariantService.InvariantReport invariants(
            @RequestHeader(value = "X-Admin-Token", required = false) String providedToken) {
        requireAdminToken(providedToken);
        return invariantService.check();
    }

    @PostMapping("/admin/reconciliation/run")
    public ReconciliationReport runReconciliation(
            @RequestHeader(value = "X-Admin-Token", required = false) String providedToken,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "repair", defaultValue = "false") boolean repair) {
        requireAdminToken(providedToken);
        return reconciliationService.run(parseInstant(from, "from"), parseInstant(to, "to"), repair);
    }

    private void requireAdminToken(String providedToken) {
        if (providedToken == null
                || !MessageDigest.isEqual(adminToken, providedToken.getBytes(StandardCharsets.UTF_8))) {
            throw new UnauthorizedException("Missing or invalid admin token");
        }
    }

    private static Instant parseInstant(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    field + " must be an ISO-8601 instant");
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException exception) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    field + " must be an ISO-8601 instant");
        }
    }
}
