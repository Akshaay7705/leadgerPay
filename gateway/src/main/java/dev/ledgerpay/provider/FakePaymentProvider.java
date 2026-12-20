package dev.ledgerpay.provider;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

@Component
@ConditionalOnProperty(name = "ledgerpay.payment-provider", havingValue = "fake", matchIfMissing = true)
public class FakePaymentProvider implements PaymentProvider {

    public enum FailureMode {
        NONE,
        DECLINE,
        TIMEOUT_AFTER_SUCCESS
    }

    private final JdbcClient jdbc;
    private final Map<String, ProviderCharge> inMemoryCharges = new ConcurrentHashMap<>();
    private final AtomicReference<FailureMode> nextFailure = new AtomicReference<>(FailureMode.NONE);
    private final AtomicReference<Duration> nextDelay = new AtomicReference<>();

    public FakePaymentProvider() {
        this(null);
    }

    @Autowired
    public FakePaymentProvider(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void failNextCharge(FailureMode mode) {
        nextFailure.set(mode == null ? FailureMode.NONE : mode);
    }

    public void delayNextCharge(Duration delay) {
        nextDelay.set(delay);
    }

    public void reset() {
        nextFailure.set(FailureMode.NONE);
        nextDelay.set(null);
        if (jdbc != null) {
            jdbc.sql("DELETE FROM fake_provider_charges").update();
        } else {
            inMemoryCharges.clear();
        }
    }

    @Override
    public ChargeResult charge(UUID topupId, long amountMinor, String currency, String idempotencyKey) {
        Duration delay = nextDelay.getAndSet(null);
        if (delay != null && !delay.isZero() && !delay.isNegative()) {
            try {
                Thread.sleep(delay.toMillis());
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new PaymentProviderException("provider_interrupted", "Charge was interrupted");
            }
        }

        FailureMode failure = nextFailure.getAndSet(FailureMode.NONE);
        if (failure == FailureMode.DECLINE) {
            return ChargeResult.failed("card_declined");
        }

        ProviderCharge charge = recordCharge(topupId, amountMinor, currency, idempotencyKey);
        if (failure == FailureMode.TIMEOUT_AFTER_SUCCESS) {
            throw new PaymentProviderException("provider_timeout",
                    "Provider succeeded but the response timed out");
        }
        return ChargeResult.succeeded(charge.providerChargeId());
    }

    @Override
    public List<ProviderCharge> listCharges(Instant from, Instant to) {
        if (jdbc == null) {
            return inMemoryCharges.values().stream()
                    .filter(charge -> !charge.createdAt().isBefore(from) && !charge.createdAt().isAfter(to))
                    .toList();
        }
        return jdbc.sql("""
                        SELECT provider_charge_id, topup_id, amount_minor, currency, succeeded, created_at
                        FROM fake_provider_charges
                        WHERE created_at >= ? AND created_at <= ?
                        ORDER BY created_at, provider_charge_id
                        """)
                .params(OffsetDateTime.ofInstant(from, ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(to, ZoneOffset.UTC))
                .query((rs, rowNum) -> mapCharge(rs))
                .list();
    }

    private ProviderCharge recordCharge(UUID topupId, long amountMinor, String currency, String idempotencyKey) {
        if (jdbc == null) {
            return inMemoryCharges.computeIfAbsent(idempotencyKey,
                    key -> new ProviderCharge(
                            deterministicChargeId(key),
                            topupId,
                            amountMinor,
                            currency,
                            Instant.now(),
                            true));
        }
        jdbc.sql("""
                        INSERT INTO fake_provider_charges
                            (idempotency_key, provider_charge_id, topup_id, amount_minor, currency, succeeded)
                        VALUES (?, ?, ?, ?, ?, true)
                        ON CONFLICT (idempotency_key) DO NOTHING
                        """)
                .params(idempotencyKey, deterministicChargeId(idempotencyKey), topupId,
                        amountMinor, currency)
                .update();
        return jdbc.sql("""
                        SELECT provider_charge_id, topup_id, amount_minor, currency, succeeded, created_at
                        FROM fake_provider_charges
                        WHERE idempotency_key = ?
                        """)
                .param(idempotencyKey)
                .query((rs, rowNum) -> mapCharge(rs))
                .single();
    }

    private static ProviderCharge mapCharge(ResultSet rs) throws SQLException {
        return new ProviderCharge(
                rs.getString("provider_charge_id"),
                rs.getObject("topup_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getBoolean("succeeded"));
    }

    private static String deterministicChargeId(String idempotencyKey) {
        UUID uuid = UUID.nameUUIDFromBytes(("fake:" + idempotencyKey).getBytes(StandardCharsets.UTF_8));
        return "ch_fake_" + uuid.toString().replace("-", "");
    }
}
