package dev.ledgerpay.payments;

public record Resource(String id, long amountMinor, String currency, boolean reusable, String content) {
}
