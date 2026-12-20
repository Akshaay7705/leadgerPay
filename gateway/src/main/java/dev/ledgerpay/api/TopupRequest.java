package dev.ledgerpay.api;

public record TopupRequest(long amountMinor, String currency) {
}
