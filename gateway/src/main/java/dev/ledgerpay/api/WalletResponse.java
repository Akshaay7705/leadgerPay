package dev.ledgerpay.api;

import java.util.UUID;

public record WalletResponse(
        UUID walletId,
        String currency,
        long balanceMinor,
        long derivedBalanceMinor) {
}
