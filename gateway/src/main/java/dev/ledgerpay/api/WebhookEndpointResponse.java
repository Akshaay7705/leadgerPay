package dev.ledgerpay.api;

public record WebhookEndpointResponse(String endpointId, String url, String secret) {
}
