package dev.ledgerpay.idempotency;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Opt-in runner so operators can execute the backfill by starting the gateway with
 * {@code ledgerpay.idempotency.backfill.run-on-startup=true}. The runner fails fast if any NULL
 * rows remain after the job finishes.
 */
@Component
@ConditionalOnProperty(name = "ledgerpay.idempotency.backfill.run-on-startup", havingValue = "true")
public class IdempotencyCurrencyBackfillRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyCurrencyBackfillRunner.class);

    private final IdempotencyCurrencyBackfill backfill;
    private final int batchSize;

    public IdempotencyCurrencyBackfillRunner(
            IdempotencyCurrencyBackfill backfill,
            @Value("${ledgerpay.idempotency.backfill.batch-size:500}") int batchSize) {
        this.backfill = backfill;
        this.batchSize = batchSize;
    }

    @Override
    public void run(ApplicationArguments args) {
        IdempotencyCurrencyBackfill.BackfillResult result = backfill.run(batchSize);
        log.info("Idempotency currency backfill finished: {}", result);
        if (!result.complete()) {
            throw new IllegalStateException(
                    "Idempotency currency backfill left " + result.remainingNull() + " NULL rows");
        }
    }
}
