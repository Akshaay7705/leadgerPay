package dev.ledgerpay.proof;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.ledgerpay.support.PostgresIntegrationTest;
import dev.ledgerpay.support.ProofAssertions;
import dev.ledgerpay.support.ProofIntegrationTest;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.spring.JqwikSpringSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@JqwikSpringSupport
class ProofPropertyTest extends ProofIntegrationTest {

    private static final AtomicInteger SEQUENCE_COUNTER = new AtomicInteger();

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    dev.ledgerpay.ledger.InvariantService invariantService;

    @Provide
    Arbitrary<List<Integer>> encodedSteps() {
        return Arbitraries.integers().between(0, 9999)
                .list().ofMinSize(8).ofMaxSize(20);
    }

    @Property(tries = 12)
    void randomOperationSequencesPreserveInvariants(@ForAll("encodedSteps") List<Integer> encodedSteps)
            throws Exception {
        int sequenceId = SEQUENCE_COUNTER.incrementAndGet();
        SequenceState state = new SequenceState("prop-" + sequenceId + "-"
                + UUID.randomUUID().toString().substring(0, 8));

        for (int index = 0; index < encodedSteps.size(); index++) {
            int code = encodedSteps.get(index);
            int operation = Math.floorMod(code, 10);
            int p1 = (code / 10) % 10;
            int p2 = (code / 100) % 10;
            switch (operation) {
                case 0 -> createWallet(state);
                case 1, 2 -> topup(state, p1, p2);
                case 3, 4 -> pay(state, p1, p2);
                case 5 -> retrySameKey(state, p1 + p2);
                case 6 -> retryWithDifferentKey(state, p1 + p2);
                case 7 -> retrySameKeyWithDifferentBody(state, p1 + p2);
                case 8, 9 -> concurrentDuplicates(state, p1, p2);
                default -> throw new IllegalStateException("Unexpected operation " + operation);
            }
        }

        if (state.wallets.isEmpty()) {
            createWallet(state);
        }
        if (state.history.isEmpty()) {
            topup(state, 0, 0);
        }

        ProofAssertions proofAssertions = new ProofAssertions(jdbc, invariantService);
        proofAssertions.assertAll();
        assertIdempotencyEffects(state);
    }

    private void createWallet(SequenceState state) throws Exception {
        String key = state.nextKey("wallet");
        RequestRef ref = new RequestRef("/v1/wallets", key, "{\"currency\":\"USD\"}", RequestKind.WALLET);
        Snapshot snapshot = send(ref);
        state.history.add(ref);
        recordOutcome(state, ref, snapshot);
        if (snapshot.status() == 201) {
            state.wallets.add(snapshot.json().get("wallet_id").asText());
        }
    }

    private void topup(SequenceState state, int walletChoice, int amountChoice) throws Exception {
        String walletId = wallet(state, walletChoice);
        long amount = 100L * (1 + amountChoice % 5);
        String key = state.nextKey("topup");
        String body = "{\"amount_minor\":" + amount + ",\"currency\":\"USD\"}";
        sendWithHistory(state, "/v1/wallets/" + walletId + "/topups", key, body, RequestKind.TOPUP);
    }

    private void pay(SequenceState state, int walletChoice, int resourceChoice) throws Exception {
        String walletId = wallet(state, walletChoice);
        String resource = resourceChoice % 2 == 0 ? "quote" : "report";
        String invoiceId = createInvoice(resource);
        String key = state.nextKey("pay");
        String body = "{\"invoice_id\":\"" + invoiceId + "\",\"wallet_id\":\"" + walletId + "\"}";
        sendWithHistory(state, "/v1/payments", key, body, RequestKind.PAYMENT);
    }

    private void retrySameKey(SequenceState state, int historyChoice) throws Exception {
        if (state.history.isEmpty()) {
            createWallet(state);
        }
        RequestRef ref = state.history.get(historyChoice % state.history.size());
        Set<String> priorSuccesses = state.successfulResponses.get(ref.idKey());
        Snapshot prior = priorSuccesses == null || priorSuccesses.isEmpty()
                ? null
                : new Snapshot(Integer.parseInt(priorSuccesses.iterator().next().split(":", 2)[0]),
                        priorSuccesses.iterator().next().split(":", 2)[1]);
        if (prior == null) {
            // The first request failed and was released, so retrying with the same body and key is
            // allowed to run again; there is no completed response to compare against.
            Snapshot snapshot = send(ref);
            recordOutcome(state, ref, snapshot);
            return;
        }
        Snapshot replay = send(ref);
        assertThat(replay.status()).isEqualTo(prior.status());
        assertThat(replay.body()).isEqualTo(prior.body());
        recordOutcome(state, ref, replay);
    }

    private void retryWithDifferentKey(SequenceState state, int historyChoice) throws Exception {
        if (state.history.isEmpty()) {
            createWallet(state);
        }
        RequestRef original = state.history.get(historyChoice % state.history.size());
        String key = state.nextKey("retry-" + original.kind().name().toLowerCase());
        RequestRef ref = new RequestRef(original.path(), key, original.body(), original.kind());
        sendWithHistory(state, ref.path(), ref.key(), ref.body(), ref.kind());
    }

    private void retrySameKeyWithDifferentBody(SequenceState state, int historyChoice) throws Exception {
        RequestRef original = state.history.stream()
                .filter(ref -> state.successfulResponses.containsKey(ref.idKey()))
                .skip(historyChoice % Math.max(1, state.history.size()))
                .findFirst()
                .orElse(null);
        if (original == null) {
            createWallet(state);
            original = state.history.stream()
                    .filter(ref -> state.successfulResponses.containsKey(ref.idKey()))
                    .findFirst()
                    .orElseThrow();
        }
        String differentBody = mutateBody(original);
        Snapshot snapshot = send(new RequestRef(original.path(), original.key(), differentBody, original.kind()));
        assertThat(snapshot.status()).as("same key with different body must return 422").isEqualTo(422);
        assertThat(snapshot.json().get("error").get("code").asText())
                .isEqualTo("idempotency_key_conflict");
    }

    private void concurrentDuplicates(SequenceState state, int p1, int p2) throws Exception {
        String walletId = wallet(state, p1);
        RequestKind kind = p2 % 2 == 0 ? RequestKind.TOPUP : RequestKind.PAYMENT;
        String path;
        String body;
        String key;
        if (kind == RequestKind.TOPUP) {
            path = "/v1/wallets/" + walletId + "/topups";
            body = "{\"amount_minor\":" + (100L * (1 + p1 % 3)) + ",\"currency\":\"USD\"}";
            key = state.nextKey("concurrent-topup");
        } else {
            String invoiceId = createInvoice("quote");
            path = "/v1/payments";
            body = "{\"invoice_id\":\"" + invoiceId + "\",\"wallet_id\":\"" + walletId + "\"}";
            key = state.nextKey("concurrent-pay");
        }
        RequestRef ref = new RequestRef(path, key, body, kind);
        int copies = 2 + (p2 % 3);
        ExecutorService executor = Executors.newFixedThreadPool(copies);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Snapshot>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < copies; i++) {
                futures.add(executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return send(ref);
                }));
            }
            start.countDown();
            List<Snapshot> snapshots = new ArrayList<>();
            for (Future<Snapshot> future : futures) {
                Snapshot snapshot = future.get(30, TimeUnit.SECONDS);
                assertThat(snapshot.status()).isLessThan(500);
                snapshots.add(snapshot);
            }
            assertThat(snapshots).anySatisfy(snapshot ->
                    assertThat(snapshot.status()).isIn(200, 201, 409));
            for (Snapshot snapshot : snapshots) {
                if (snapshot.status() >= 200 && snapshot.status() < 300) {
                    recordOutcome(state, ref, snapshot);
                }
            }
            state.history.add(ref);
        } finally {
            executor.shutdownNow();
        }
    }

    private void sendWithHistory(SequenceState state, String path, String key, String body, RequestKind kind)
            throws Exception {
        RequestRef ref = new RequestRef(path, key, body, kind);
        Snapshot snapshot = send(ref);
        state.history.add(ref);
        recordOutcome(state, ref, snapshot);
    }

    private Snapshot send(RequestRef ref) throws Exception {
        MvcResult result = mockMvc.perform(post(ref.path())
                        .header("Idempotency-Key", ref.key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ref.body()))
                .andReturn();
        return toSnapshot(result);
    }

    private String createInvoice(String resource) throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/resources/" + resource)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(402);
        JsonNode json = objectMapper.readTree(result.getResponse().getContentAsString());
        return json.get("invoice_id").asText();
    }

    private String wallet(SequenceState state, int choice) throws Exception {
        if (state.wallets.isEmpty()) {
            createWallet(state);
        }
        return state.wallets.get(choice % state.wallets.size());
    }

    private String mutateBody(RequestRef ref) throws Exception {
        ObjectNode node = (ObjectNode) objectMapper.readTree(ref.body());
        if (node.has("amount_minor")) {
            node.put("amount_minor", node.get("amount_minor").asLong() + 100);
        } else if (node.has("currency")) {
            node.put("currency", "EUR");
        } else if (node.has("invoice_id")) {
            node.put("invoice_id", UUID.randomUUID().toString());
        } else {
            node.put("changed", true);
        }
        return objectMapper.writeValueAsString(node);
    }

    private void recordOutcome(SequenceState state, RequestRef ref, Snapshot snapshot) {
        if (snapshot.status() < 200 || snapshot.status() >= 300) {
            return;
        }
        String encoded = snapshot.status() + ":" + snapshot.body();
        state.successfulResponses
                .computeIfAbsent(ref.idKey(), ignored -> new LinkedHashSet<>())
                .add(encoded);
        JsonNode json = snapshot.json();
        String effectId;
        switch (ref.kind()) {
            case WALLET -> effectId = "wallet:" + json.get("wallet_id").asText();
            case TOPUP -> {
                String topupId = json.get("topup_id").asText();
                effectId = "topup:" + topupId;
                state.topupChargeIds.put(ref.idKey(), json.get("provider_charge_id").asText());
            }
            case PAYMENT -> {
                String invoiceId = json.get("invoice_id").asText();
                effectId = "payment:" + invoiceId;
                state.paymentInvoiceIds.put(ref.idKey(), invoiceId);
            }
            default -> throw new IllegalStateException("Unexpected kind");
        }
        state.effects.computeIfAbsent(ref.idKey(), ignored -> new LinkedHashSet<>()).add(effectId);
    }

    private Snapshot toSnapshot(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        JsonNode json = body.isEmpty() ? null : objectMapper.readTree(body);
        return new Snapshot(result.getResponse().getStatus(), body, json);
    }

    private void assertIdempotencyEffects(SequenceState state) {
        for (Map.Entry<String, Set<String>> entry : state.effects.entrySet()) {
            assertThat(entry.getValue())
                    .as("one idempotency key must cause at most one effect")
                    .hasSizeLessThanOrEqualTo(1);
        }
        for (Map.Entry<String, Set<String>> entry : state.successfulResponses.entrySet()) {
            assertThat(entry.getValue())
                    .as("successful responses for the same key and body must be identical")
                    .hasSizeLessThanOrEqualTo(1);
        }
        for (String chargeId : state.topupChargeIds.values()) {
            long ledgerCount = jdbc.sql(
                            "SELECT count(*) FROM ledger_transactions WHERE business_key = ?")
                    .param("topup:" + chargeId)
                    .query(Long.class)
                    .single();
            assertThat(ledgerCount).as("ledger transaction for top-up charge %s", chargeId).isEqualTo(1);
            long topupCount = jdbc.sql(
                            "SELECT count(*) FROM topups WHERE provider_charge_id = ? AND status = 'COMPLETED'")
                    .param(chargeId)
                    .query(Long.class)
                    .single();
            assertThat(topupCount).isEqualTo(1);
        }
        for (String invoiceId : state.paymentInvoiceIds.values()) {
            long ledgerCount = jdbc.sql(
                            "SELECT count(*) FROM ledger_transactions WHERE business_key = ?")
                    .param("payment:" + invoiceId)
                    .query(Long.class)
                    .single();
            assertThat(ledgerCount).as("payment ledger transaction for invoice %s", invoiceId).isEqualTo(1);
        }
        long leakedInProgress = jdbc.sql("""
                        SELECT count(*)
                        FROM idempotency_keys
                        WHERE idempotency_key LIKE ?
                          AND state <> 'COMPLETED'
                        """)
                .param(state.prefix + "%")
                .query(Long.class)
                .single();
        assertThat(leakedInProgress).as("no idempotency key may be left IN_PROGRESS").isZero();
    }

    private enum RequestKind {
        WALLET, TOPUP, PAYMENT
    }

    private record RequestRef(String path, String key, String body, RequestKind kind) {
        String idKey() {
            return path + "|" + key;
        }
    }

    private record Snapshot(int status, String body, JsonNode json) {
        Snapshot(int status, String body) {
            this(status, body, null);
        }
    }

    private static final class SequenceState {

        private final String prefix;
        private final List<String> wallets = new ArrayList<>();
        private final List<RequestRef> history = new ArrayList<>();
        private final Map<String, Set<String>> successfulResponses = new LinkedHashMap<>();
        private final Map<String, Set<String>> effects = new LinkedHashMap<>();
        private final Map<String, String> topupChargeIds = new LinkedHashMap<>();
        private final Map<String, String> paymentInvoiceIds = new LinkedHashMap<>();
        private final AtomicInteger keyCounter = new AtomicInteger();

        private SequenceState(String prefix) {
            this.prefix = prefix;
        }

        private String nextKey(String purpose) {
            return prefix + "-" + purpose + "-" + keyCounter.incrementAndGet();
        }
    }
}
