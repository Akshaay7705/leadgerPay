package dev.ledgerpay.provider;

import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentCreateParams;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StripePaymentProviderTest {

    @Test
    void refusesToStartWithKeysThatAreNotStripeTestKeys() {
        assertThatThrownBy(() -> new StripePaymentProvider(null, "sk_live_123"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sk_test_");

        assertThatThrownBy(() -> new StripePaymentProvider(null, ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sk_test_");
    }

    @Test
    void buildsTestModeConfirmedPaymentIntentParams() {
        StripePaymentProvider provider = new StripePaymentProvider(null, "sk_test_dummy");
        UUID topupId = UUID.randomUUID();
        String walletId = UUID.randomUUID().toString();

        PaymentIntentCreateParams params = provider.buildCreateParams(walletId, topupId, 500, "USD");

        assertThat(params.getAmount()).isEqualTo(500L);
        assertThat(params.getCurrency()).isEqualTo("usd");
        assertThat(params.getPaymentMethod()).isEqualTo("pm_card_visa");
        assertThat(params.getConfirm()).isTrue();
        assertThat(params.getAutomaticPaymentMethods()).isNotNull();
        assertThat(params.getAutomaticPaymentMethods().getEnabled()).isTrue();
        assertThat(params.getAutomaticPaymentMethods().getAllowRedirects())
                .isEqualTo(PaymentIntentCreateParams.AutomaticPaymentMethods.AllowRedirects.NEVER);
        assertThat(params.getMetadata())
                .containsEntry("wallet_id", walletId)
                .containsEntry("topup_id", topupId.toString());
    }

    @Test
    void passesOurIdempotencyKeyInRequestOptions() {
        StripePaymentProvider provider = new StripePaymentProvider(null, "sk_test_dummy");

        RequestOptions options = provider.buildRequestOptions("client-idempotency-key");

        assertThat(options.getIdempotencyKey()).isEqualTo("client-idempotency-key");
    }
}
