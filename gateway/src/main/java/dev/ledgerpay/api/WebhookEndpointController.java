package dev.ledgerpay.api;

import dev.ledgerpay.common.JsonResponse;
import dev.ledgerpay.webhooks.WebhookEndpointService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WebhookEndpointController {

    private final WebhookEndpointService webhookEndpointService;

    public WebhookEndpointController(WebhookEndpointService webhookEndpointService) {
        this.webhookEndpointService = webhookEndpointService;
    }

    @PostMapping("/v1/webhook-endpoints")
    public ResponseEntity<String> createEndpoint(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) WebhookEndpointRequest request) {
        JsonResponse response = webhookEndpointService.createEndpoint(idempotencyKey, request);
        return WalletController.toResponse(response);
    }
}
