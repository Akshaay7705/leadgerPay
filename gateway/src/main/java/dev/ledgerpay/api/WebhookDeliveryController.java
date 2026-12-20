package dev.ledgerpay.api;

import dev.ledgerpay.webhooks.WebhookDeliveryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WebhookDeliveryController {

    private final WebhookDeliveryService webhookDeliveryService;

    public WebhookDeliveryController(WebhookDeliveryService webhookDeliveryService) {
        this.webhookDeliveryService = webhookDeliveryService;
    }

    @GetMapping("/v1/webhook-deliveries")
    public WebhookDeliveryResponse.WebhookDeliveryList listDeliveries(
            @RequestParam(value = "status", required = false) String status) {
        return new WebhookDeliveryResponse.WebhookDeliveryList(
                webhookDeliveryService.listDeliveries(status));
    }
}
