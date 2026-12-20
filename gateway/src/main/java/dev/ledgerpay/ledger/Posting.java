package dev.ledgerpay.ledger;

public record Posting(long accountId, Direction direction, long amountMinor, String currency) {
}
