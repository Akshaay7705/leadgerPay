package dev.ledgerpay.payments;

import dev.ledgerpay.api.PaymentRequiredResponse;
import dev.ledgerpay.api.ResourceResponse;

public record AccessResult(ResourceResponse resource, PaymentRequiredResponse paymentRequired) {

    public boolean granted() {
        return resource != null;
    }
}
