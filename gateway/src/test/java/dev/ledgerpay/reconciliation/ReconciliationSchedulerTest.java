package dev.ledgerpay.reconciliation;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ReconciliationSchedulerTest {

    @Test
    void disabledSchedulerDoesNothingAndEnabledSchedulerUsesLookbackWindow() {
        AtomicBoolean called = new AtomicBoolean(false);
        AtomicReference<Instant> capturedFrom = new AtomicReference<>();
        AtomicReference<Instant> capturedTo = new AtomicReference<>();
        AtomicBoolean capturedRepair = new AtomicBoolean(false);

        ReconciliationService service = new ReconciliationService(null, null, null, null) {
            @Override
            public ReconciliationReport run(Instant from, Instant to, boolean repair) {
                called.set(true);
                capturedFrom.set(from);
                capturedTo.set(to);
                capturedRepair.set(repair);
                return new ReconciliationReport(UUID.randomUUID(), from, to, repair, Instant.now(),
                        new ReconciliationSummary(0, 0, 0, 0, 0, 0), List.of());
            }
        };

        new ReconciliationScheduler(service, false, Duration.ofHours(1), false).scheduledRun();
        assertThat(called).isFalse();

        Instant before = Instant.now();
        new ReconciliationScheduler(service, true, Duration.ofHours(1), true).scheduledRun();
        Instant after = Instant.now();

        assertThat(called).isTrue();
        assertThat(capturedRepair).isTrue();
        assertThat(capturedTo.get()).isBetween(before, after);
        assertThat(capturedFrom.get()).isEqualTo(capturedTo.get().minus(Duration.ofHours(1)));
    }
}
