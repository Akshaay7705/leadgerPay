package dev.ledgerpay.reconciliation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.common.ApiException;
import dev.ledgerpay.payments.TopupService;
import dev.ledgerpay.provider.PaymentProvider;
import dev.ledgerpay.provider.ProviderCharge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);
    private static final String TOPUP_BUSINESS_KEY_PREFIX = "topup:";

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final PaymentProvider paymentProvider;
    private final TopupService topupService;

    public ReconciliationService(JdbcClient jdbc,
                                 ObjectMapper objectMapper,
                                 PaymentProvider paymentProvider,
                                 TopupService topupService) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.paymentProvider = paymentProvider;
        this.topupService = topupService;
    }

    public ReconciliationReport run(Instant from, Instant to, boolean repair) {
        validateWindow(from, to);
        Instant generatedAt = Instant.now();
        UUID reportId = UUID.randomUUID();

        Map<String, ProviderCharge> providerById = new LinkedHashMap<>();
        for (ProviderCharge charge : paymentProvider.listCharges(from, to)) {
            if (charge != null && charge.succeeded()) {
                providerById.put(charge.providerChargeId(), charge);
            }
        }

        Map<String, TopupRow> completedInWindow = loadCompletedTopupsInWindow(from, to);
        Set<String> ledgerChargeIdsInWindow = loadLedgerChargeIdsInWindow(from, to);

        Map<UUID, TopupRow> topupByProviderTopupId = new HashMap<>();
        for (ProviderCharge charge : providerById.values()) {
            if (charge.topupId() != null && !topupByProviderTopupId.containsKey(charge.topupId())) {
                topupByProviderTopupId.put(charge.topupId(), findTopupById(charge.topupId()).orElse(null));
            }
        }

        Set<String> chargeIds = new LinkedHashSet<>();
        chargeIds.addAll(providerById.keySet());
        chargeIds.addAll(completedInWindow.keySet());
        chargeIds.addAll(ledgerChargeIdsInWindow);

        List<ReconciliationItem> items = new ArrayList<>();
        for (String chargeId : chargeIds) {
            ProviderCharge providerCharge = providerById.get(chargeId);
            LedgerView ledger = findLedger(chargeId).orElse(null);
            TopupRow topup = null;
            if (providerCharge != null && providerCharge.topupId() != null) {
                topup = topupByProviderTopupId.get(providerCharge.topupId());
            }
            if (topup == null) {
                topup = completedInWindow.get(chargeId);
            }
            items.add(classify(chargeId, providerCharge, topup, ledger));
        }

        if (repair) {
            items = repairMissingInLedger(items, providerById);
        }

        ReconciliationReport report = new ReconciliationReport(
                reportId,
                from,
                to,
                repair,
                generatedAt,
                summarize(items),
                List.copyOf(items));
        store(report);
        return report;
    }

    private void validateWindow(Instant from, Instant to) {
        if (from == null || to == null) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    "from and to query parameters are required ISO-8601 instants");
        }
        if (from.isAfter(to)) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    "from must not be after to");
        }
    }

    private Map<String, TopupRow> loadCompletedTopupsInWindow(Instant from, Instant to) {
        List<TopupRow> rows = jdbc.sql("""
                        SELECT id, wallet_id, amount_minor, currency, status, provider_charge_id
                        FROM topups
                        WHERE status = 'COMPLETED'
                          AND provider_charge_id IS NOT NULL
                          AND updated_at >= ?
                          AND updated_at <= ?
                        """)
                .params(toOffsetDateTime(from), toOffsetDateTime(to))
                .query((rs, rowNum) -> mapTopup(rs))
                .list();
        Map<String, TopupRow> byChargeId = new LinkedHashMap<>();
        for (TopupRow row : rows) {
            byChargeId.put(row.providerChargeId(), row);
        }
        return byChargeId;
    }

    private Set<String> loadLedgerChargeIdsInWindow(Instant from, Instant to) {
        List<String> keys = jdbc.sql("""
                        SELECT business_key
                        FROM ledger_transactions
                        WHERE kind = 'TOPUP'
                          AND business_key LIKE 'topup:%'
                          AND created_at >= ?
                          AND created_at <= ?
                        """)
                .params(toOffsetDateTime(from), toOffsetDateTime(to))
                .query(String.class)
                .list();
        Set<String> chargeIds = new LinkedHashSet<>();
        for (String key : keys) {
            chargeIds.add(key.substring(TOPUP_BUSINESS_KEY_PREFIX.length()));
        }
        return chargeIds;
    }

    private Optional<TopupRow> findTopupById(UUID topupId) {
        return jdbc.sql("""
                        SELECT id, wallet_id, amount_minor, currency, status, provider_charge_id
                        FROM topups
                        WHERE id = ?
                        """)
                .param(topupId)
                .query((rs, rowNum) -> mapTopup(rs))
                .optional();
    }

    private Optional<LedgerView> findLedger(String providerChargeId) {
        List<LedgerEntryRow> rows = jdbc.sql("""
                        SELECT t.id AS transaction_id,
                               e.account_id,
                               a.code AS account_code,
                               e.direction,
                               e.amount_minor,
                               e.currency
                        FROM ledger_transactions t
                        JOIN ledger_entries e ON e.transaction_id = t.id
                        JOIN accounts a ON a.id = e.account_id
                        WHERE t.business_key = ?
                        ORDER BY e.id
                        """)
                .param(TOPUP_BUSINESS_KEY_PREFIX + providerChargeId)
                .query((rs, rowNum) -> new LedgerEntryRow(
                        rs.getLong("transaction_id"),
                        rs.getLong("account_id"),
                        rs.getString("account_code"),
                        rs.getString("direction"),
                        rs.getLong("amount_minor"),
                        rs.getString("currency").trim()))
                .list();
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        long transactionId = rows.get(0).transactionId();
        List<LedgerEntry> entries = rows.stream()
                .map(row -> new LedgerEntry(
                        row.accountId(), row.accountCode(), row.direction(),
                        row.amountMinor(), row.currency()))
                .toList();
        return Optional.of(new LedgerView(transactionId, entries));
    }

    private ReconciliationItem classify(String chargeId,
                                        ProviderCharge providerCharge,
                                        TopupRow topup,
                                        LedgerView ledger) {
        if (providerCharge == null) {
            if (ledger != null && ledger.entries().size() > 2) {
                return duplicateInLedgerItem(chargeId, topup, ledger, null);
            }
            return item(
                    ReconciliationCategory.MISSING_AT_PROVIDER,
                    chargeId,
                    topup,
                    amount(topup, ledger),
                    currency(topup, ledger),
                    "No provider charge was found in the window for our completed top-up or ledger entry");
        }

        if (ledger != null && ledger.entries().size() > 2) {
            return duplicateInLedgerItem(chargeId, topup, ledger, providerCharge);
        }
        if (topup != null && differsFromProvider(topup, providerCharge)) {
            return amountMismatchItem(chargeId, topup, ledger, providerCharge,
                    "Provider charge is " + providerCharge.amountMinor() + " "
                            + providerCharge.currency() + " but top-up is " + topup.amountMinor()
                            + " " + topup.currency());
        }
        if (ledger != null && ledgerDiffersFromProvider(ledger, providerCharge)) {
            return amountMismatchItem(chargeId, topup, ledger, providerCharge,
                    "Provider charge is " + providerCharge.amountMinor() + " "
                            + providerCharge.currency() + " but ledger entries do not match");
        }
        if (ledger == null) {
            return item(
                    ReconciliationCategory.MISSING_IN_LEDGER,
                    chargeId,
                    topupForItem(topup, providerCharge),
                    providerCharge.amountMinor(),
                    providerCharge.currency(),
                    "Provider charge has no ledger transaction for business key "
                            + TOPUP_BUSINESS_KEY_PREFIX + chargeId);
        }
        if (!isCompletedForProviderCharge(topup, providerCharge)) {
            return item(
                    ReconciliationCategory.MISSING_IN_LEDGER,
                    chargeId,
                    topupForItem(topup, providerCharge),
                    providerCharge.amountMinor(),
                    providerCharge.currency(),
                    "Provider charge is not linked to a COMPLETED top-up");
        }
        return item(
                ReconciliationCategory.MATCHED,
                chargeId,
                topup,
                providerCharge.amountMinor(),
                providerCharge.currency(),
                "Provider charge, completed top-up, and ledger transaction agree");
    }

    private ReconciliationItem duplicateInLedgerItem(String chargeId,
                                                     TopupRow topup,
                                                     LedgerView ledger,
                                                     ProviderCharge providerCharge) {
        Long amountMinor = providerCharge != null
                ? providerCharge.amountMinor()
                : topup != null ? topup.amountMinor() : ledger.entries().get(0).amountMinor();
        String currency = providerCharge != null
                ? providerCharge.currency()
                : topup != null ? topup.currency() : ledger.entries().get(0).currency();
        TopupRow itemTopup = topupForItem(topup, providerCharge);
        return item(
                ReconciliationCategory.DUPLICATE_IN_LEDGER,
                chargeId,
                itemTopup,
                amountMinor,
                currency,
                "Ledger transaction " + TOPUP_BUSINESS_KEY_PREFIX + chargeId + " has "
                        + ledger.entries().size() + " entries; expected 2");
    }

    private ReconciliationItem amountMismatchItem(String chargeId,
                                                 TopupRow topup,
                                                 LedgerView ledger,
                                                 ProviderCharge providerCharge,
                                                 String message) {
        return item(
                ReconciliationCategory.AMOUNT_MISMATCH,
                chargeId,
                topupForItem(topup, providerCharge),
                providerCharge.amountMinor(),
                providerCharge.currency(),
                message);
    }

    private ReconciliationItem item(ReconciliationCategory category,
                                    String providerChargeId,
                                    TopupRow topup,
                                    Long amountMinor,
                                    String currency,
                                    String message) {
        return new ReconciliationItem(
                category,
                providerChargeId,
                topup == null ? null : topup.id(),
                topup == null ? null : topup.walletId(),
                amountMinor,
                currency,
                false,
                null,
                message);
    }

    private static TopupRow topupForItem(TopupRow topup, ProviderCharge providerCharge) {
        if (topup != null) {
            return topup;
        }
        if (providerCharge != null && providerCharge.topupId() != null) {
            return new TopupRow(providerCharge.topupId(), null, providerCharge.amountMinor(),
                    providerCharge.currency(), "MISSING", null);
        }
        return null;
    }

    private static Long amount(TopupRow topup, LedgerView ledger) {
        if (topup != null) {
            return topup.amountMinor();
        }
        if (ledger != null && !ledger.entries().isEmpty()) {
            return ledger.entries().get(0).amountMinor();
        }
        return null;
    }

    private static String currency(TopupRow topup, LedgerView ledger) {
        if (topup != null) {
            return topup.currency();
        }
        if (ledger != null && !ledger.entries().isEmpty()) {
            return ledger.entries().get(0).currency();
        }
        return null;
    }

    private static boolean differsFromProvider(TopupRow topup, ProviderCharge providerCharge) {
        return topup.amountMinor() != providerCharge.amountMinor()
                || !Objects.equals(topup.currency(), providerCharge.currency());
    }

    private static boolean ledgerDiffersFromProvider(LedgerView ledger, ProviderCharge providerCharge) {
        if (ledger.entries().size() != 2) {
            return true;
        }
        for (LedgerEntry entry : ledger.entries()) {
            if (entry.amountMinor() != providerCharge.amountMinor()
                    || !Objects.equals(entry.currency(), providerCharge.currency())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCompletedForProviderCharge(TopupRow topup, ProviderCharge providerCharge) {
        return topup != null
                && "COMPLETED".equals(topup.status())
                && Objects.equals(topup.providerChargeId(), providerCharge.providerChargeId());
    }

    private List<ReconciliationItem> repairMissingInLedger(List<ReconciliationItem> items,
                                                           Map<String, ProviderCharge> providerById) {
        List<ReconciliationItem> repairedItems = new ArrayList<>();
        for (ReconciliationItem item : items) {
            if (item.category() != ReconciliationCategory.MISSING_IN_LEDGER) {
                repairedItems.add(item);
                continue;
            }
            ProviderCharge charge = providerById.get(item.providerChargeId());
            if (charge == null) {
                repairedItems.add(item);
                continue;
            }
            try {
                topupService.recoverCharge(charge);
                log.info("Reconciliation repaired missing ledger entry for provider charge {}",
                        charge.providerChargeId());
                repairedItems.add(new ReconciliationItem(
                        item.category(), item.providerChargeId(), item.topupId(), item.walletId(),
                        item.amountMinor(), item.currency(), true, null, item.message()));
            } catch (RuntimeException exception) {
                String error = exception.getMessage() == null
                        ? exception.getClass().getSimpleName()
                        : exception.getMessage();
                log.warn("Reconciliation could not repair provider charge {}: {}",
                        charge.providerChargeId(), error);
                repairedItems.add(new ReconciliationItem(
                        item.category(), item.providerChargeId(), item.topupId(), item.walletId(),
                        item.amountMinor(), item.currency(), false, error, item.message()));
            }
        }
        return repairedItems;
    }

    private static ReconciliationSummary summarize(List<ReconciliationItem> items) {
        long matched = 0;
        long missingInLedger = 0;
        long missingAtProvider = 0;
        long amountMismatch = 0;
        long duplicateInLedger = 0;
        long repaired = 0;
        for (ReconciliationItem item : items) {
            switch (item.category()) {
                case MATCHED -> matched++;
                case MISSING_IN_LEDGER -> missingInLedger++;
                case MISSING_AT_PROVIDER -> missingAtProvider++;
                case AMOUNT_MISMATCH -> amountMismatch++;
                case DUPLICATE_IN_LEDGER -> duplicateInLedger++;
            }
            if (item.repaired()) {
                repaired++;
            }
        }
        return new ReconciliationSummary(matched, missingInLedger, missingAtProvider,
                amountMismatch, duplicateInLedger, repaired);
    }

    private void store(ReconciliationReport report) {
        String reportJson;
        try {
            reportJson = objectMapper.writeValueAsString(report);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize reconciliation report", exception);
        }
        jdbc.sql("""
                        INSERT INTO reconciliation_reports
                            (id, window_from, window_to, repair, report, created_at)
                        VALUES (?, ?, ?, ?, ?::jsonb, ?)
                        """)
                .params(report.reportId(), toOffsetDateTime(report.from()),
                        toOffsetDateTime(report.to()), report.repair(), reportJson,
                        toOffsetDateTime(report.generatedAt()))
                .update();
    }

    private static OffsetDateTime toOffsetDateTime(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static TopupRow mapTopup(ResultSet rs) throws SQLException {
        return new TopupRow(
                rs.getObject("id", UUID.class),
                rs.getObject("wallet_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency").trim(),
                rs.getString("status"),
                rs.getString("provider_charge_id"));
    }

    private record TopupRow(
            UUID id,
            UUID walletId,
            long amountMinor,
            String currency,
            String status,
            String providerChargeId) {
    }

    private record LedgerView(long transactionId, List<LedgerEntry> entries) {
    }

    private record LedgerEntry(
            long accountId,
            String accountCode,
            String direction,
            long amountMinor,
            String currency) {
    }

    private record LedgerEntryRow(
            long transactionId,
            long accountId,
            String accountCode,
            String direction,
            long amountMinor,
            String currency) {
    }
}
