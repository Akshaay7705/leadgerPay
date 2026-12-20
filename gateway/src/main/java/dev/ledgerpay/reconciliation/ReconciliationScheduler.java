package dev.ledgerpay.reconciliation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
public class ReconciliationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);

    private final ReconciliationService reconciliationService;
    private final boolean scheduledEnabled;
    private final Duration lookback;
    private final boolean repair;

    public ReconciliationScheduler(
            ReconciliationService reconciliationService,
            @Value("${ledgerpay.reconciliation.scheduled-enabled:false}") boolean scheduledEnabled,
            @Value("${ledgerpay.reconciliation.lookback:PT1H}") Duration lookback,
            @Value("${ledgerpay.reconciliation.repair-on-schedule:false}") boolean repair) {
        this.reconciliationService = reconciliationService;
        this.scheduledEnabled = scheduledEnabled;
        this.lookback = lookback;
        this.repair = repair;
    }

    @Scheduled(fixedDelayString = "${ledgerpay.reconciliation.interval-ms:60000}")
    public void scheduledRun() {
        if (!scheduledEnabled) {
            return;
        }
        Instant to = Instant.now();
        Instant from = to.minus(lookback);
        try {
            ReconciliationReport report = reconciliationService.run(from, to, repair);
            log.info("Scheduled reconciliation finished: matched={} missingInLedger={} repaired={}",
                    report.summary().matched(), report.summary().missingInLedger(),
                    report.summary().repaired());
        } catch (RuntimeException exception) {
            log.warn("Scheduled reconciliation failed", exception);
        }
    }
}
