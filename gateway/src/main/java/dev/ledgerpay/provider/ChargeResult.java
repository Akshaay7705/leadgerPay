package dev.ledgerpay.provider;

public record ChargeResult(String providerChargeId, boolean succeeded, String failureCode) {

    public static ChargeResult succeeded(String providerChargeId) {
        return new ChargeResult(providerChargeId, true, null);
    }

    public static ChargeResult failed(String failureCode) {
        return new ChargeResult(null, false, failureCode);
    }
}
