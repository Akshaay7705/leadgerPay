package dev.ledgerpay.api;

import dev.ledgerpay.payments.AccessResult;
import dev.ledgerpay.payments.ResourceAccessService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ResourceController {

    private final ResourceAccessService resourceAccessService;

    public ResourceController(ResourceAccessService resourceAccessService) {
        this.resourceAccessService = resourceAccessService;
    }

    @GetMapping("/v1/resources/{id}")
    public ResponseEntity<?> getResource(
            @PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        AccessResult result = resourceAccessService.access(id, authorization);
        if (result.granted()) {
            return ResponseEntity.ok(result.resource());
        }
        return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Payment realm=ledgerpay")
                .body(result.paymentRequired());
    }
}
