package dev.ledgerpay.api;

import dev.ledgerpay.common.JsonResponse;
import dev.ledgerpay.payments.TopupService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TopupController {

    private final TopupService topupService;

    public TopupController(TopupService topupService) {
        this.topupService = topupService;
    }

    @PostMapping("/v1/wallets/{id}/topups")
    public ResponseEntity<String> createTopup(
            @PathVariable String id,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) TopupRequest request) {
        JsonResponse response = topupService.createTopup(id, idempotencyKey, request);
        return WalletController.toResponse(response);
    }
}
