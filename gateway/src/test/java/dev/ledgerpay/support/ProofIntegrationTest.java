package dev.ledgerpay.support;

import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;

/**
 * A separate fresh PostgreSQL container for the Phase 7 proof tests, so global money-conservation
 * checks are not polluted by tests that deliberately append raw rows to the shared test database.
 */
@SpringBootTest(properties = {
        "ledgerpay.admin-token=test-admin-token",
        "ledgerpay.receipt-secret=test-receipt-secret",
        "ledgerpay.outbox.polling-enabled=false",
        "ledgerpay.webhooks.scheduling-enabled=false",
        "ledgerpay.webhooks.max-attempts=3",
        "ledgerpay.webhooks.base-backoff-ms=10",
        "spring.kafka.listener.auto-startup=false",
        "spring.datasource.hikari.maximum-pool-size=40"
})
@AutoConfigureMockMvc
public abstract class ProofIntegrationTest {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    static {
        POSTGRES.start();
        KAFKA.start();
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }
}
