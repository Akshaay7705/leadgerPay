package dev.ledgerpay.webhooks;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookDispatcherBackoffTest {

    @Test
    void backoffGrowsExponentiallyWithJitterAndIsCapped() {
        long base = 100;
        long max = 1000;
        for (int i = 0; i < 50; i++) {
            assertInRange(WebhookDispatcher.backoffMillis(1, base, max), 100, 150);
            assertInRange(WebhookDispatcher.backoffMillis(2, base, max), 200, 300);
            assertInRange(WebhookDispatcher.backoffMillis(3, base, max), 400, 600);
            assertInRange(WebhookDispatcher.backoffMillis(4, base, max), 800, 1000);
            assertThat(WebhookDispatcher.backoffMillis(5, base, max)).isEqualTo(1000);
        }
    }

    private static void assertInRange(long value, long min, long max) {
        assertThat(value).isBetween(min, max);
    }
}
