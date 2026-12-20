package dev.ledgerpay.provider;

import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.CardException;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.StripeCollection;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentCreateParams;
import com.stripe.param.PaymentIntentListParams;
import com.stripe.service.PaymentIntentService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "ledgerpay.payment-provider", havingValue = "stripe")
public class StripePaymentProvider implements PaymentProvider {

    private final JdbcClient jdbc;
    private final PaymentIntentService paymentIntents;

    public StripePaymentProvider(JdbcClient jdbc,
                                 @Value("${stripe.secret-key:}") String secretKey) {
        if (secretKey == null || !secretKey.startsWith("sk_test_")) {
            throw new IllegalStateException("Stripe secret key must be a test key starting with sk_test_");
        }
        this.jdbc = jdbc;
        this.paymentIntents = new StripeClient(secretKey).paymentIntents();
    }

    @Override
    public ChargeResult charge(UUID topupId, long amountMinor, String currency, String idempotencyKey) {
        String walletId = jdbc.sql("SELECT wallet_id::text FROM topups WHERE id = ?")
                .param(topupId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new PaymentProviderException("topup_not_found",
                        "No topup row exists for " + topupId));

        PaymentIntentCreateParams params = buildCreateParams(walletId, topupId, amountMinor, currency);
        RequestOptions options = buildRequestOptions(idempotencyKey);
        try {
            PaymentIntent intent = paymentIntents.create(params, options);
            if ("succeeded".equals(intent.getStatus())) {
                return ChargeResult.succeeded(intent.getId());
            }
            return ChargeResult.failed(intent.getStatus() == null ? "not_succeeded" : intent.getStatus());
        } catch (CardException exception) {
            return ChargeResult.failed(exception.getCode() == null ? "card_declined" : exception.getCode());
        } catch (ApiConnectionException exception) {
            throw new PaymentProviderException("provider_timeout",
                    "Stripe connection failed while confirming the payment", exception);
        } catch (StripeException exception) {
            throw new PaymentProviderException("stripe_error",
                    "Stripe charge failed: " + exception.getMessage(), exception);
        }
    }

    @Override
    public List<ProviderCharge> listCharges(Instant from, Instant to) {
        PaymentIntentListParams.Created created = PaymentIntentListParams.Created.builder()
                .setGte(from.getEpochSecond())
                .setLte(to.getEpochSecond())
                .build();
        PaymentIntentListParams params = PaymentIntentListParams.builder()
                .setCreated(created)
                .setLimit(100L)
                .build();
        try {
            StripeCollection<PaymentIntent> page = paymentIntents.list(params);
            List<ProviderCharge> charges = new ArrayList<>();
            for (PaymentIntent intent : page.autoPagingIterable()) {
                Map<String, String> metadata = intent.getMetadata();
                if (metadata == null) {
                    continue;
                }
                String rawTopupId = metadata.get("topup_id");
                if (rawTopupId == null) {
                    continue;
                }
                UUID topupId;
                try {
                    topupId = UUID.fromString(rawTopupId);
                } catch (IllegalArgumentException exception) {
                    continue;
                }
                if (intent.getCreated() == null || intent.getAmount() == null || intent.getCurrency() == null) {
                    continue;
                }
                charges.add(new ProviderCharge(
                        intent.getId(),
                        topupId,
                        intent.getAmount(),
                        intent.getCurrency().toUpperCase(Locale.ROOT),
                        Instant.ofEpochSecond(intent.getCreated()),
                        "succeeded".equals(intent.getStatus())));
            }
            return charges;
        } catch (StripeException exception) {
            throw new PaymentProviderException("stripe_list_failed",
                    "Stripe charge listing failed: " + exception.getMessage(), exception);
        }
    }

    PaymentIntentCreateParams buildCreateParams(String walletId, UUID topupId,
                                                long amountMinor, String currency) {
        return PaymentIntentCreateParams.builder()
                .setAmount(amountMinor)
                .setCurrency(currency.toLowerCase(Locale.ROOT))
                .setPaymentMethod("pm_card_visa")
                .setConfirm(true)
                .setAutomaticPaymentMethods(PaymentIntentCreateParams.AutomaticPaymentMethods.builder()
                        .setEnabled(true)
                        .setAllowRedirects(
                                PaymentIntentCreateParams.AutomaticPaymentMethods.AllowRedirects.NEVER)
                        .build())
                .putMetadata("wallet_id", walletId)
                .putMetadata("topup_id", topupId.toString())
                .build();
    }

    RequestOptions buildRequestOptions(String idempotencyKey) {
        return RequestOptions.builder()
                .setIdempotencyKey(idempotencyKey)
                .build();
    }
}
