package dev.ledgerpay.chaos;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public class LoadGenerator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) {
        try {
            if (args.length < 1) {
                usageAndExit();
            }
            String mode = args[0];
            Map<String, String> options = parseOptions(args, 1);
            switch (mode) {
                case "setup" -> setup(options);
                case "load" -> load(options);
                default -> usageAndExit();
            }
        } catch (Exception exception) {
            System.err.println("LoadGenerator failed: " + exception.getMessage());
            exception.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void setup(Map<String, String> options) throws Exception {
        String baseUrl = required(options, "base-url");
        Path workDir = Path.of(required(options, "work-dir"));
        String runId = required(options, "run-id");
        int walletCount = Integer.parseInt(options.getOrDefault("wallets", "10"));
        long fundingMinor = Long.parseLong(options.getOrDefault("funding-minor", "100000"));
        Duration timeout = Duration.ofSeconds(Long.parseLong(options.getOrDefault("timeout-seconds", "120")));
        Instant deadline = Instant.now().plus(timeout);

        Files.createDirectories(workDir);
        HttpClient client = httpClient();
        AtomicLong setupRequests = new AtomicLong();
        List<String> walletIds = new ArrayList<>();

        for (int i = 0; i < walletCount; i++) {
            String walletKey = runId + "-wallet-" + i;
            HttpResult walletResult = sendUntilSuccess(client, "POST", baseUrl + "/v1/wallets",
                    walletKey, "{\"currency\":\"USD\"}", deadline, setupRequests, true);
            JsonNode walletJson = MAPPER.readTree(walletResult.body());
            String walletId = walletJson.get("wallet_id").asText();
            walletIds.add(walletId);

            String topupKey = runId + "-topup-" + i;
            String topupBody = "{\"amount_minor\":" + fundingMinor + ",\"currency\":\"USD\"}";
            sendUntilSuccess(client, "POST", baseUrl + "/v1/wallets/" + walletId + "/topups",
                    topupKey, topupBody, deadline, setupRequests, true);
            System.out.println("wallet " + (i + 1) + "/" + walletCount + " funded: " + walletId);
        }

        Files.writeString(workDir.resolve("wallets.txt"),
                String.join("\n", walletIds) + "\n", StandardCharsets.UTF_8);
        Map<String, String> summary = new TreeMap<>();
        summary.put("wallets_created", String.valueOf(walletIds.size()));
        summary.put("topups_completed", String.valueOf(walletIds.size()));
        summary.put("setup_http_requests", String.valueOf(setupRequests.get()));
        summary.put("funding_minor_each", String.valueOf(fundingMinor));
        writeProperties(workDir.resolve("setup.properties"), summary);
        System.out.println("Setup complete: " + walletIds.size() + " wallets funded");
    }

    private static void load(Map<String, String> options) throws Exception {
        String baseUrl = required(options, "base-url");
        Path workDir = Path.of(required(options, "work-dir"));
        String runId = required(options, "run-id");
        int payments = Integer.parseInt(options.getOrDefault("payments", "120"));
        int workers = Integer.parseInt(options.getOrDefault("workers", "16"));
        int paceMinMs = Integer.parseInt(options.getOrDefault("pace-min-ms", "250"));
        int paceMaxMs = Integer.parseInt(options.getOrDefault("pace-max-ms", "550"));
        Duration timeout = Duration.ofSeconds(Long.parseLong(options.getOrDefault("timeout-seconds", "240")));
        Instant deadline = Instant.now().plus(timeout);

        List<String> wallets = Files.readAllLines(workDir.resolve("wallets.txt"), StandardCharsets.UTF_8)
                .stream().map(String::trim).filter(line -> !line.isEmpty()).toList();
        if (wallets.isEmpty()) {
            throw new IllegalStateException("No wallets found in " + workDir.resolve("wallets.txt"));
        }

        long seed = System.nanoTime();
        Stats stats = new Stats();
        HttpClient client = httpClient();
        ExecutorService workersPool = Executors.newFixedThreadPool(workers);
        ExecutorService attemptPool = Executors.newVirtualThreadPerTaskExecutor();
        long startedNanos = System.nanoTime();

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int index = 0; index < payments; index++) {
                final int paymentIndex = index;
                futures.add(workersPool.submit(() -> {
                    processPayment(paymentIndex, baseUrl, runId, wallets, client, attemptPool,
                            new Random(seed ^ paymentIndex), paceMinMs, paceMaxMs, deadline, stats);
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(timeout.toSeconds() + 60, TimeUnit.SECONDS);
            }
        } finally {
            workersPool.shutdownNow();
            attemptPool.shutdownNow();
        }

        double seconds = (System.nanoTime() - startedNanos) / 1_000_000_000.0;
        Map<String, String> summary = new TreeMap<>();
        summary.put("logical_payments", String.valueOf(payments));
        summary.put("logical_payments_succeeded", String.valueOf(stats.logicalSucceeded.sum()));
        summary.put("logical_payments_failed", String.valueOf(stats.logicalFailed.sum()));
        summary.put("payment_requests_sent", String.valueOf(stats.paymentRequests.sum()));
        summary.put("scheduled_duplicates", String.valueOf(stats.scheduledDuplicates.sum()));
        summary.put("retry_requests", String.valueOf(stats.retryRequests.sum()));
        summary.put("duplicate_requests", String.valueOf(stats.scheduledDuplicates.sum() + stats.retryRequests.sum()));
        summary.put("concurrent_duplicate_groups", String.valueOf(stats.concurrentGroups.sum()));
        summary.put("delayed_duplicate_groups", String.valueOf(stats.delayedGroups.sum()));
        summary.put("single_attempt_groups", String.valueOf(stats.singleGroups.sum()));
        summary.put("replay_responses", String.valueOf(stats.replayResponses.sum()));
        summary.put("transport_errors", String.valueOf(stats.transportErrors.sum()));
        summary.put("http_5xx_responses", String.valueOf(stats.serverErrors.sum()));
        summary.put("in_progress_responses", String.valueOf(stats.inProgressResponses.sum()));
        summary.put("mismatched_successful_responses", String.valueOf(stats.mismatchedResponses.sum()));
        summary.put("invoice_lookup_requests", String.valueOf(stats.invoiceLookupRequests.sum()));
        summary.put("random_seed", String.valueOf(seed));
        summary.put("load_duration_seconds", String.format("%.2f", seconds));
        summary.putAll(stats.statusCounts());

        writeProperties(workDir.resolve("load.properties"), summary);
        System.out.println("Load complete: succeeded=" + stats.logicalSucceeded.sum()
                + " failed=" + stats.logicalFailed.sum()
                + " payment_requests=" + stats.paymentRequests.sum()
                + " duration_seconds=" + String.format("%.2f", seconds));
        if (stats.logicalFailed.sum() > 0 || stats.mismatchedResponses.sum() > 0) {
            System.exit(2);
        }
    }

    private static void processPayment(int index, String baseUrl, String runId, List<String> wallets,
                                       HttpClient client, ExecutorService attemptPool, Random random,
                                       int paceMinMs, int paceMaxMs, Instant deadline, Stats stats) {
        String key = runId + "-pay-" + index;
        try {
            int paceSpan = Math.max(1, paceMaxMs - paceMinMs + 1);
            sleepMillis(paceMinMs + random.nextInt(paceSpan));
            if (!Instant.now().isBefore(deadline)) {
                failPayment(index, key, "timed out before starting", deadline, stats);
                return;
            }
            String invoiceId = createInvoice(baseUrl, client, random, deadline, stats);
            String walletId = wallets.get(random.nextInt(wallets.size()));
            String body = "{\"invoice_id\":\"" + invoiceId + "\",\"wallet_id\":\"" + walletId + "\"}";
            int copies = 1 + random.nextInt(5);
            List<HttpResult> initialResults = new ArrayList<>();

            if (copies == 1) {
                stats.singleGroups.increment();
                initialResults.add(sendPayment(client, baseUrl, key, body, stats));
            } else {
                stats.scheduledDuplicates.add(copies - 1);
                boolean concurrent = random.nextBoolean();
                if (concurrent) {
                    stats.concurrentGroups.increment();
                    initialResults = runConcurrentCopies(client, baseUrl, key, body, copies, stats,
                            attemptPool);
                } else {
                    stats.delayedGroups.increment();
                    initialResults = runDelayedCopies(client, baseUrl, key, body, copies, random, stats,
                            attemptPool);
                }
            }

            String firstSuccessBody = firstSuccessfulBody(initialResults, stats);
            boolean succeeded = firstSuccessBody != null;
            while (!succeeded && Instant.now().isBefore(deadline)) {
                sleepMillis(250 + random.nextInt(450));
                if (!Instant.now().isBefore(deadline)) {
                    break;
                }
                stats.retryRequests.increment();
                HttpResult retry = sendPayment(client, baseUrl, key, body, stats);
                if (retry.is2xx()) {
                    succeeded = true;
                    break;
                }
                if (retry.status() == 409) {
                    String code = errorCode(retry.body());
                    if ("insufficient_funds".equals(code)) {
                        failPayment(index, key, "insufficient_funds", deadline, stats);
                        return;
                    }
                    if (!"idempotency_in_progress".equals(code)
                            && !"invoice_already_paid".equals(code)) {
                        failPayment(index, key, "unexpected 409 " + code, deadline, stats);
                        return;
                    }
                } else if (retry.status() >= 400 && retry.status() < 500) {
                    failPayment(index, key, "unexpected status " + retry.status() + " " + retry.body(),
                            deadline, stats);
                    return;
                }
            }

            if (!succeeded) {
                failPayment(index, key, "timed out waiting for a successful payment", deadline, stats);
                return;
            }
            stats.logicalSucceeded.increment();
        } catch (Exception exception) {
            failPayment(index, key, "exception " + exception.getMessage(), deadline, stats);
        }
    }

    private static void failPayment(int index, String key, String reason, Instant deadline, Stats stats) {
        stats.logicalFailed.increment();
        System.err.println("Payment " + index + " (" + key + ") failed: " + reason
                + (Instant.now().isAfter(deadline) ? " (deadline reached)" : ""));
    }

    private static List<HttpResult> runConcurrentCopies(HttpClient client, String baseUrl, String key,
                                                        String body, int copies, Stats stats,
                                                        ExecutorService attemptPool) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResult>> futures = new ArrayList<>();
        for (int i = 0; i < copies; i++) {
            futures.add(attemptPool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return sendPayment(client, baseUrl, key, body, stats);
            }));
        }
        start.countDown();
        return collect(futures);
    }

    private static List<HttpResult> runDelayedCopies(HttpClient client, String baseUrl, String key,
                                                     String body, int copies, Random random, Stats stats,
                                                     ExecutorService attemptPool) throws Exception {
        List<Future<HttpResult>> futures = new ArrayList<>();
        for (int i = 0; i < copies; i++) {
            int delayMillis = 10 + random.nextInt(490);
            futures.add(attemptPool.submit(() -> {
                Thread.sleep(delayMillis);
                return sendPayment(client, baseUrl, key, body, stats);
            }));
        }
        return collect(futures);
    }

    private static List<HttpResult> collect(List<Future<HttpResult>> futures) throws Exception {
        List<HttpResult> results = new ArrayList<>();
        for (Future<HttpResult> future : futures) {
            results.add(future.get(15, TimeUnit.SECONDS));
        }
        return results;
    }

    private static String firstSuccessfulBody(List<HttpResult> results, Stats stats) {
        String first = null;
        for (HttpResult result : results) {
            if (!result.is2xx()) {
                continue;
            }
            if (first == null) {
                first = result.body();
            } else {
                stats.replayResponses.increment();
                if (!first.equals(result.body())) {
                    stats.mismatchedResponses.increment();
                }
            }
        }
        return first;
    }

    private static String createInvoice(String baseUrl, HttpClient client, Random random, Instant deadline,
                                        Stats stats) throws Exception {
        String resource = random.nextBoolean() ? "report" : "quote";
        while (Instant.now().isBefore(deadline)) {
            stats.invoiceLookupRequests.increment();
            HttpResult result = send(client, "GET", baseUrl + "/v1/resources/" + resource, null, null);
            if (result.status() == 402) {
                JsonNode json = MAPPER.readTree(result.body());
                return json.get("invoice_id").asText();
            }
            if (result.status() >= 400 && result.status() < 500) {
                throw new IllegalStateException("Unexpected invoice lookup status " + result.status()
                        + " body=" + result.body());
            }
            sleepMillis(250);
        }
        throw new IllegalStateException("Timed out creating an invoice");
    }

    private static HttpResult sendPayment(HttpClient client, String baseUrl, String key, String body,
                                          Stats stats) {
        stats.paymentRequests.increment();
        HttpResult result = send(client, "POST", baseUrl + "/v1/payments", key, body);
        stats.recordPaymentResult(result);
        return result;
    }

    private static HttpResult sendUntilSuccess(HttpClient client, String method, String url, String key,
                                               String body, Instant deadline, AtomicLong counter,
                                               boolean expectJson) throws Exception {
        while (Instant.now().isBefore(deadline)) {
            counter.incrementAndGet();
            HttpResult result = send(client, method, url, key, body);
            if (result.is2xx()) {
                if (expectJson) {
                    MAPPER.readTree(result.body());
                }
                return result;
            }
            if (result.status() == 409 && "idempotency_in_progress".equals(errorCode(result.body()))) {
                sleepMillis(300);
                continue;
            }
            if (result.status() >= 400 && result.status() < 500) {
                throw new IllegalStateException(method + " " + url + " returned " + result.status()
                        + " body=" + result.body());
            }
            sleepMillis(300);
        }
        throw new IllegalStateException("Timed out calling " + method + " " + url);
    }

    private static HttpResult send(HttpClient client, String method, String url, String idempotencyKey,
                                   String body) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(4))
                    .header("Accept", "application/json");
            if (idempotencyKey != null) {
                builder.header("Idempotency-Key", idempotencyKey);
            }
            if ("GET".equals(method)) {
                builder.GET();
            } else {
                builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body));
            }
            HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return new HttpResult(response.statusCode(), response.body(), null);
        } catch (Exception exception) {
            return new HttpResult(0, "", exception.getClass().getSimpleName() + ": " + exception.getMessage());
        }
    }

    private static String errorCode(String body) {
        try {
            JsonNode json = MAPPER.readTree(body);
            JsonNode error = json.get("error");
            return error == null || error.get("code") == null ? "" : error.get("code").asText();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static HttpClient httpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    private static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static Map<String, String> parseOptions(String[] args, int start) {
        Map<String, String> options = new HashMap<>();
        for (int i = start; i < args.length; i += 2) {
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("Missing value for option " + args[i]);
            }
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("Expected --option, got " + args[i]);
            }
            options.put(args[i].substring(2), args[i + 1]);
        }
        return options;
    }

    private static String required(Map<String, String> options, String key) {
        String value = options.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required option --" + key);
        }
        return value;
    }

    private static void writeProperties(Path path, Map<String, String> values) throws IOException {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            builder.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
        }
        Files.writeString(path, builder.toString(), StandardCharsets.UTF_8);
    }

    private static void usageAndExit() {
        System.err.println("Usage:");
        System.err.println("  LoadGenerator setup --base-url URL --work-dir DIR --run-id ID");
        System.err.println("  LoadGenerator load  --base-url URL --work-dir DIR --run-id ID --payments N");
        System.exit(1);
    }

    private record HttpResult(int status, String body, String error) {
        boolean is2xx() {
            return status >= 200 && status < 300;
        }
    }

    private static final class Stats {
        final LongAdder logicalSucceeded = new LongAdder();
        final LongAdder logicalFailed = new LongAdder();
        final LongAdder paymentRequests = new LongAdder();
        final LongAdder scheduledDuplicates = new LongAdder();
        final LongAdder retryRequests = new LongAdder();
        final LongAdder concurrentGroups = new LongAdder();
        final LongAdder delayedGroups = new LongAdder();
        final LongAdder singleGroups = new LongAdder();
        final LongAdder replayResponses = new LongAdder();
        final LongAdder transportErrors = new LongAdder();
        final LongAdder serverErrors = new LongAdder();
        final LongAdder inProgressResponses = new LongAdder();
        final LongAdder mismatchedResponses = new LongAdder();
        final LongAdder invoiceLookupRequests = new LongAdder();
        final ConcurrentHashMap<String, LongAdder> statuses = new ConcurrentHashMap<>();

        void recordPaymentResult(HttpResult result) {
            if (result.error() != null || result.status() == 0) {
                transportErrors.increment();
                statuses.computeIfAbsent("transport_error", ignored -> new LongAdder()).increment();
                return;
            }
            if (result.status() >= 500) {
                serverErrors.increment();
            }
            if (result.status() == 409 && "idempotency_in_progress".equals(errorCode(result.body()))) {
                inProgressResponses.increment();
            }
            statuses.computeIfAbsent(String.valueOf(result.status()), ignored -> new LongAdder()).increment();
        }

        Map<String, String> statusCounts() {
            Map<String, String> counts = new TreeMap<>();
            for (Map.Entry<String, LongAdder> entry : statuses.entrySet()) {
                counts.put("status_" + entry.getKey(), String.valueOf(entry.getValue().sum()));
            }
            return counts;
        }
    }
}
