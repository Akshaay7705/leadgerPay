package dev.ledgerpay.api;

public record PaymentRequest(String invoiceId, String walletId) {
}
