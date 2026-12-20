package dev.ledgerpay.proof;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.support.ProofAssertions;
import dev.ledgerpay.support.ProofIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class ProofConcurrencyTest extends ProofIntegrationTest {

    private static final int THREADS = 200;
    private static final int WALLETS = 20;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    dev.ledgerpay.ledger.InvariantService invariantService;

    @Test
    void twoHundredThreadsPreserveInvariants() throws Exception {
        String runPrefix = "conc-" + UUID.randomUUID().toString().substring(0, 8);
        List<String> walletIds = createFundedWallets(runPrefix);
        List<String> invoiceIds = createInvoices(80);

        Random random = new Random(20261219L);
        List<Task> tasks = new ArrayList<>();
        int logicalOperations = 0;
        for (int i = 0; i < 240; i++) {
            logicalOperations++;
            String walletId = walletIds.get(random.nextInt(walletIds.size()));
            Task task;
            if (random.nextInt(100) < 40) {
                long amount = 100L * (1 + random.nextInt(5));
                String key = runPrefix + "-topup-" + i;
                String body = "{\"amount_minor\":" + amount + ",\"currency\":\"USD\"}";
                task = new Task("topup", "/v1/wallets/" + walletId + "/topups", key, body,
                        walletId, null, amount);
            } else {
                String invoiceId = invoiceIds.get(random.nextInt(invoiceIds.size()));
                String key = runPrefix + "-pay-" + i;
                String body = "{\"invoice_id\":\"" + invoiceId + "\",\"wallet_id\":\"" + walletId + "\"}";
                task = new Task("payment", "/v1/payments", key, body,
                        walletId, invoiceId, null);
            }
            int copies = random.nextInt(100) < 45 ? 2 + random.nextInt(2) : 1;
            for (int copy = 0; copy < copies; copy++) {
                tasks.add(task);
            }
        }
        assertThat(tasks.size()).isGreaterThan(THREADS);

        Map<String, Set<String>> successfulResponses = new ConcurrentHashMap<>();
        Map<String, Set<String>> effectsByKey = new ConcurrentHashMap<>();
        ConcurrentLinkedQueue<String> unexpectedFailures = new ConcurrentLinkedQueue<>();
        AtomicInteger successfulTopups = new AtomicInteger();
        AtomicInteger successfulPayments = new AtomicInteger();
        ConcurrentHashMap<Integer, AtomicInteger> statusCounts = new ConcurrentHashMap<>();
        AtomicInteger nextTask = new AtomicInteger();
        AtomicInteger requests = new AtomicInteger();

        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int thread = 0; thread < THREADS; thread++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(30, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting to start");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted while waiting to start", exception);
                    }
                    int index;
                    while ((index = nextTask.getAndIncrement()) < tasks.size()) {
                        Task task = tasks.get(index);
                        try {
                            Snapshot snapshot = execute(task);
                            requests.incrementAndGet();
                            statusCounts.computeIfAbsent(snapshot.status(), ignored -> new AtomicInteger())
                                    .incrementAndGet();
                            if (snapshot.status() >= 500) {
                                unexpectedFailures.add(task.kind() + " " + task.key() + " -> "
                                        + snapshot.status() + " " + snapshot.body());
                                continue;
                            }
                            if (snapshot.status() >= 200 && snapshot.status() < 300) {
                                String responseIdentity = snapshot.status() + ":" + snapshot.body();
                                successfulResponses
                                        .computeIfAbsent(task.key(), ignored -> ConcurrentHashMap.newKeySet())
                                        .add(responseIdentity);
                                JsonNode json = objectMapper.readTree(snapshot.body());
                                String effect;
                                if ("topup".equals(task.kind())) {
                                    effect = "topup:" + json.get("topup_id").asText();
                                    successfulTopups.incrementAndGet();
                                } else {
                                    effect = "payment:" + json.get("invoice_id").asText();
                                    successfulPayments.incrementAndGet();
                                }
                                effectsByKey
                                        .computeIfAbsent(task.key(), ignored -> ConcurrentHashMap.newKeySet())
                                        .add(effect);
                            }
                        } catch (Exception exception) {
                            unexpectedFailures.add(task.kind() + " " + task.key() + " threw "
                                    + exception);
                        }
                    }
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(180, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(unexpectedFailures).isEmpty();
        assertThat(requests.get()).isEqualTo(tasks.size());
        assertThat(successfulTopups.get()).isGreaterThan(0);
        assertThat(successfulPayments.get()).isGreaterThan(0);

        for (Map.Entry<String, Set<String>> entry : successfulResponses.entrySet()) {
            assertThat(entry.getValue())
                    .as("successful responses for key %s must be identical", entry.getKey())
                    .hasSize(1);
        }
        for (Map.Entry<String, Set<String>> entry : effectsByKey.entrySet()) {
            assertThat(entry.getValue())
                    .as("key %s must cause at most one effect", entry.getKey())
                    .hasSizeLessThanOrEqualTo(1);
        }

        long leakedInProgress = jdbc.sql("""
                        SELECT count(*)
                        FROM idempotency_keys
                        WHERE idempotency_key LIKE ?
                          AND state <> 'COMPLETED'
                        """)
                .param(runPrefix + "%")
                .query(Long.class)
                .single();
        assertThat(leakedInProgress).as("no idempotency key may be left IN_PROGRESS").isZero();

        ProofAssertions proofAssertions = new ProofAssertions(jdbc, invariantService);
        proofAssertions.assertAll();
    }

    private List<String> createFundedWallets(String runPrefix) throws Exception {
        List<String> walletIds = new ArrayList<>();
        for (int i = 0; i < WALLETS; i++) {
            MvcResult created = mockMvc.perform(post("/v1/wallets")
                            .header("Idempotency-Key", runPrefix + "-wallet-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"currency\":\"USD\"}"))
                    .andReturn();
            assertThat(created.getResponse().getStatus()).isEqualTo(201);
            String walletId = objectMapper.readTree(created.getResponse().getContentAsString())
                    .get("wallet_id").asText();
            walletIds.add(walletId);

            MvcResult funded = mockMvc.perform(post("/v1/wallets/" + walletId + "/topups")
                            .header("Idempotency-Key", runPrefix + "-fund-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"amount_minor\":1000,\"currency\":\"USD\"}"))
                    .andReturn();
            assertThat(funded.getResponse().getStatus()).isEqualTo(201);
        }
        return walletIds;
    }

    private List<String> createInvoices(int count) throws Exception {
        List<String> invoiceIds = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            MvcResult result = mockMvc.perform(get("/v1/resources/report")).andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(402);
            invoiceIds.add(objectMapper.readTree(result.getResponse().getContentAsString())
                    .get("invoice_id").asText());
        }
        return invoiceIds;
    }

    private Snapshot execute(Task task) throws Exception {
        MvcResult result = mockMvc.perform(post(task.path())
                        .header("Idempotency-Key", task.key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(task.body()))
                .andReturn();
        return new Snapshot(result.getResponse().getStatus(), result.getResponse().getContentAsString());
    }

    private record Task(
            String kind,
            String path,
            String key,
            String body,
            String walletId,
            String invoiceId,
            Long amount) {
    }

    private record Snapshot(int status, String body) {
    }
}
