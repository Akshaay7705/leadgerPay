package dev.ledgerpay.chaos;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public class InvariantChecker {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> EXPECTED_INVARIANTS = Set.of(
            "global_sum_zero",
            "transactions_balanced",
            "cached_balances_match_entries",
            "no_negative_wallet",
            "money_conserved");

    public static void main(String[] args) {
        int exitCode = 0;
        try {
            Map<String, String> options = parseOptions(args);
            String baseUrl = required(options, "base-url");
            String adminToken = required(options, "admin-token");
            String from = required(options, "from");
            String to = options.getOrDefault("to", Instant.now().toString());
            Path outputDir = Path.of(required(options, "output-dir"));
            Files.createDirectories(outputDir);
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .version(HttpClient.Version.HTTP_1_1)
                    .build();
            Map<String, String> summary = new TreeMap<>();
            List<String> failures = new ArrayList<>();
            boolean invariantsPassed = checkInvariants(client, baseUrl, adminToken, outputDir, summary,
                    failures);
            boolean reconciliationPassed = checkReconciliation(client, baseUrl, adminToken, from, to,
                    outputDir, summary, failures);
            boolean overall = invariantsPassed && reconciliationPassed;
            summary.put("overall_passed", String.valueOf(overall));
            summary.put("failures", String.join("; ", failures));
            writeProperties(outputDir.resolve("check.properties"), summary);
            System.out.println("Invariant checker overall_passed=" + overall);
            if (!invariantsPassed) {
                System.out.println("  /admin/invariants FAILED");
            } else {
                System.out.println("  /admin/invariants PASSED");
            }
            if (!reconciliationPassed) {
                System.out.println("  reconciliation FAILED");
            } else {
                System.out.println("  reconciliation PASSED");
            }
            for (String failure : failures) {
                System.err.println("FAIL: " + failure);
            }
            exitCode = overall ? 0 : 1;
        } catch (Exception exception) {
            System.err.println("InvariantChecker failed: " + exception.getMessage());
            exception.printStackTrace(System.err);
            exitCode = 1;
        }
        System.exit(exitCode);
    }

    private static boolean checkInvariants(HttpClient client, String baseUrl, String adminToken,
                                           Path outputDir, Map<String, String> summary,
                                           List<String> failures) throws Exception {
        HttpResponse<String> response = requestWithRetry(client, baseUrl + "/admin/invariants",
                adminToken, "GET", Instant.now().plusSeconds(60));
        Files.writeString(outputDir.resolve("invariants.json"), response.body(), StandardCharsets.UTF_8);
        summary.put("invariants_http_status", String.valueOf(response.statusCode()));
        if (response.statusCode() != 200) {
            failures.add("/admin/invariants returned HTTP " + response.statusCode());
            summary.put("invariants_passed", "false");
            return false;
        }
        JsonNode json = MAPPER.readTree(response.body());
        boolean rootPassed = json.path("passed").asBoolean(false);
        JsonNode checks = json.path("checks");
        Map<String, Boolean> seen = new LinkedHashMap<>();
        int passedCount = 0;
        if (checks.isArray()) {
            for (JsonNode check : checks) {
                String name = check.path("name").asText();
                boolean passed = check.path("passed").asBoolean(false);
                seen.put(name, passed);
                summary.put("invariant_" + name, String.valueOf(passed));
                if (passed) {
                    passedCount++;
                } else {
                    failures.add("invariant " + name + " failed");
                }
            }
        }
        for (String expected : EXPECTED_INVARIANTS) {
            if (!seen.containsKey(expected)) {
                failures.add("invariant " + expected + " missing from /admin/invariants response");
            }
        }
        boolean passed = rootPassed && seen.size() == EXPECTED_INVARIANTS.size()
                && passedCount == seen.size();
        summary.put("invariants_passed", String.valueOf(passed));
        summary.put("invariants_checks_total", String.valueOf(seen.size()));
        summary.put("invariants_checks_passed", String.valueOf(passedCount));
        if (!rootPassed) {
            failures.add("/admin/invariants reported passed=false");
        }
        return passed;
    }

    private static boolean checkReconciliation(HttpClient client, String baseUrl, String adminToken,
                                               String from, String to, Path outputDir,
                                               Map<String, String> summary, List<String> failures)
            throws Exception {
        String repairUrl = baseUrl + "/admin/reconciliation/run?from=" + encode(from)
                + "&to=" + encode(to) + "&repair=true";
        HttpResponse<String> repairResponse = requestWithRetry(client, repairUrl, adminToken, "POST",
                Instant.now().plusSeconds(60));
        Files.writeString(outputDir.resolve("reconciliation-repair.json"), repairResponse.body(),
                StandardCharsets.UTF_8);
        summary.put("reconciliation_repair_http_status", String.valueOf(repairResponse.statusCode()));
        boolean passed = true;
        if (repairResponse.statusCode() != 200) {
            failures.add("reconciliation repair run returned HTTP " + repairResponse.statusCode());
            passed = false;
        } else {
            JsonNode repair = MAPPER.readTree(repairResponse.body());
            summary.put("reconciliation_repair_report_id", repair.path("report_id").asText());
            JsonNode repairSummary = repair.path("summary");
            recordSummary("reconciliation_repair", repairSummary, summary);
            if (!repair.path("repair").asBoolean(false)) {
                failures.add("reconciliation repair report did not have repair=true");
                passed = false;
            }
            if (repair.path("report_id").isMissingNode() || repair.path("report_id").asText().isBlank()) {
                failures.add("reconciliation repair report has no report_id");
                passed = false;
            }
            if (repairSummary.path("repaired").asLong(-1) > repairSummary.path("missing_in_ledger").asLong(0)) {
                failures.add("reconciliation repaired more items than missing_in_ledger");
                passed = false;
            }
        }

        String finalTo = Instant.now().toString();
        String finalUrl = baseUrl + "/admin/reconciliation/run?from=" + encode(from)
                + "&to=" + encode(finalTo) + "&repair=false";
        HttpResponse<String> finalResponse = requestWithRetry(client, finalUrl, adminToken, "POST",
                Instant.now().plusSeconds(60));
        Files.writeString(outputDir.resolve("reconciliation-final.json"), finalResponse.body(),
                StandardCharsets.UTF_8);
        summary.put("reconciliation_final_http_status", String.valueOf(finalResponse.statusCode()));
        if (finalResponse.statusCode() != 200) {
            failures.add("final reconciliation run returned HTTP " + finalResponse.statusCode());
            summary.put("reconciliation_final_passed", "false");
            return false;
        }
        JsonNode finalReport = MAPPER.readTree(finalResponse.body());
        summary.put("reconciliation_final_report_id", finalReport.path("report_id").asText());
        JsonNode finalSummary = finalReport.path("summary");
        recordSummary("reconciliation_final", finalSummary, summary);
        long matched = finalSummary.path("matched").asLong(-1);
        long missingInLedger = finalSummary.path("missing_in_ledger").asLong(-1);
        long missingAtProvider = finalSummary.path("missing_at_provider").asLong(-1);
        long amountMismatch = finalSummary.path("amount_mismatch").asLong(-1);
        long duplicateInLedger = finalSummary.path("duplicate_in_ledger").asLong(-1);
        long repaired = finalSummary.path("repaired").asLong(-1);
        if (missingInLedger != 0 || missingAtProvider != 0 || amountMismatch != 0
                || duplicateInLedger != 0 || repaired != 0) {
            failures.add("final reconciliation summary is not clean: " + finalSummary);
            passed = false;
        }
        JsonNode items = finalReport.path("items");
        long itemCount = items.isArray() ? items.size() : -1;
        if (itemCount < 0 || matched != itemCount) {
            failures.add("final reconciliation matched count " + matched
                    + " does not equal item count " + itemCount);
            passed = false;
        }
        if (items.isArray()) {
            for (JsonNode item : items) {
                if (!"MATCHED".equals(item.path("category").asText())) {
                    failures.add("final reconciliation item is not MATCHED: " + item);
                    passed = false;
                    break;
                }
            }
        }
        summary.put("reconciliation_final_passed", String.valueOf(passed));
        return passed;
    }

    private static void recordSummary(String prefix, JsonNode summaryNode, Map<String, String> summary) {
        summary.put(prefix + "_matched", summaryNode.path("matched").asText("N/A"));
        summary.put(prefix + "_missing_in_ledger", summaryNode.path("missing_in_ledger").asText("N/A"));
        summary.put(prefix + "_missing_at_provider", summaryNode.path("missing_at_provider").asText("N/A"));
        summary.put(prefix + "_amount_mismatch", summaryNode.path("amount_mismatch").asText("N/A"));
        summary.put(prefix + "_duplicate_in_ledger", summaryNode.path("duplicate_in_ledger").asText("N/A"));
        summary.put(prefix + "_repaired", summaryNode.path("repaired").asText("N/A"));
    }

    private static HttpResponse<String> requestWithRetry(HttpClient client, String url, String adminToken,
                                                         String method, Instant deadline) throws Exception {
        Exception lastException = null;
        int lastStatus = 0;
        while (Instant.now().isBefore(deadline)) {
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .header("X-Admin-Token", adminToken)
                        .header("Accept", "application/json");
                if ("GET".equals(method)) {
                    builder.GET();
                } else {
                    builder.POST(HttpRequest.BodyPublishers.noBody());
                }
                HttpResponse<String> response = client.send(builder.build(),
                        HttpResponse.BodyHandlers.ofString());
                lastStatus = response.statusCode();
                if (response.statusCode() < 500 && response.statusCode() != 0) {
                    return response;
                }
            } catch (Exception exception) {
                lastException = exception;
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("Timed out calling " + method + " " + url
                + " lastStatus=" + lastStatus
                + (lastException == null ? "" : " lastError=" + lastException.getMessage()));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseOptions(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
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

    private static void writeProperties(Path path, Map<String, String> values) throws Exception {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            builder.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
        }
        Files.writeString(path, builder.toString(), StandardCharsets.UTF_8);
    }
}
