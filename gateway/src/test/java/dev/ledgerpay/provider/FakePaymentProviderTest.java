package dev.ledgerpay.provider;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FakePaymentProviderTest {

    @Test
    void chargeIsDeterministicAndIdempotentPerKey() {
        FakePaymentProvider provider = new FakePaymentProvider();
        UUID topupId = UUID.randomUUID();

        ChargeResult first = provider.charge(topupId, 500, "USD", "idem-1");
        ChargeResult second = provider.charge(UUID.randomUUID(), 999, "EUR", "idem-1");

        assertThat(first.succeeded()).isTrue();
        assertThat(second.providerChargeId()).isEqualTo(first.providerChargeId());
        assertThat(provider.listCharges(Instant.now().minusSeconds(60), Instant.now().plusSeconds(60)))
                .singleElement()
                .satisfies(charge -> {
                    assertThat(charge.topupId()).isEqualTo(topupId);
                    assertThat(charge.amountMinor()).isEqualTo(500);
                    assertThat(charge.currency()).isEqualTo("USD");
                });
    }

    @Test
    void declineReturnsFailureWithoutRecordingACharge() {
        FakePaymentProvider provider = new FakePaymentProvider();
        provider.failNextCharge(FakePaymentProvider.FailureMode.DECLINE);

        ChargeResult result = provider.charge(UUID.randomUUID(), 500, "USD", "idem-decline");

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failureCode()).isEqualTo("card_declined");
        assertThat(provider.listCharges(Instant.now().minusSeconds(60), Instant.now().plusSeconds(60)))
                .isEmpty();
    }

    @Test
    void timeoutAfterSuccessRecordsChargeAndRetryReturnsSameCharge() {
        FakePaymentProvider provider = new FakePaymentProvider();
        UUID topupId = UUID.randomUUID();
        provider.failNextCharge(FakePaymentProvider.FailureMode.TIMEOUT_AFTER_SUCCESS);

        assertThatThrownBy(() -> provider.charge(topupId, 500, "USD", "idem-timeout"))
                .isInstanceOf(PaymentProviderException.class)
                .hasMessageContaining("timed out");

        var charges = provider.listCharges(
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(60));
        assertThat(charges).hasSize(1);
        String chargeId = charges.get(0).providerChargeId();

        ChargeResult retry = provider.charge(topupId, 500, "USD", "idem-timeout");

        assertThat(retry.succeeded()).isTrue();
        assertThat(retry.providerChargeId()).isEqualTo(chargeId);
        assertThat(provider.listCharges(
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(60))).hasSize(1);
    }

    @Test
    void delayInjectionDelaysTheCharge() {
        FakePaymentProvider provider = new FakePaymentProvider();
        provider.delayNextCharge(Duration.ofMillis(60));
        long started = System.nanoTime();

        ChargeResult result = provider.charge(UUID.randomUUID(), 500, "USD", "idem-delay");

        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
        assertThat(result.succeeded()).isTrue();
        assertThat(elapsedMillis).isGreaterThanOrEqualTo(50);
    }
}
