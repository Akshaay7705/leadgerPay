package dev.ledgerpay.provider;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface PaymentProvider {

    ChargeResult charge(UUID topupId, long amountMinor, String currency, String idempotencyKey);

    List<ProviderCharge> listCharges(Instant from, Instant to);
}
