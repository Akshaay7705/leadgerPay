package dev.ledgerpay.common;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Component
@ConfigurationProperties(prefix = "ledgerpay")
public class LedgerPayProperties {

    private String receiptSecret;
    private Duration receiptTtl = Duration.ofMinutes(15);
    private Duration invoiceTtl = Duration.ofMinutes(15);
    private Duration idempotencyLease = Duration.ofSeconds(30);
    private String payUrl = "/v1/payments";
    private Idempotency idempotency = new Idempotency();
    private List<Resource> resources = new ArrayList<>();

    public String getReceiptSecret() {
        return receiptSecret;
    }

    public void setReceiptSecret(String receiptSecret) {
        this.receiptSecret = receiptSecret;
    }

    public Duration getReceiptTtl() {
        return receiptTtl;
    }

    public void setReceiptTtl(Duration receiptTtl) {
        this.receiptTtl = receiptTtl;
    }

    public Duration getInvoiceTtl() {
        return invoiceTtl;
    }

    public void setInvoiceTtl(Duration invoiceTtl) {
        this.invoiceTtl = invoiceTtl;
    }

    public Duration getIdempotencyLease() {
        return idempotencyLease;
    }

    public void setIdempotencyLease(Duration idempotencyLease) {
        this.idempotencyLease = idempotencyLease;
    }

    public String getPayUrl() {
        return payUrl;
    }

    public void setPayUrl(String payUrl) {
        this.payUrl = payUrl;
    }

    public Idempotency getIdempotency() {
        return idempotency;
    }

    public void setIdempotency(Idempotency idempotency) {
        this.idempotency = idempotency;
    }

    public List<Resource> getResources() {
        return resources;
    }

    public void setResources(List<Resource> resources) {
        this.resources = resources;
    }

    public static class Idempotency {

        private boolean currencyReadEnabled;

        public boolean isCurrencyReadEnabled() {
            return currencyReadEnabled;
        }

        public void setCurrencyReadEnabled(boolean currencyReadEnabled) {
            this.currencyReadEnabled = currencyReadEnabled;
        }
    }

    public static class Resource {

        private String id;
        private long amountMinor;
        private String currency;
        private boolean reusable;
        private String content;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public long getAmountMinor() {
            return amountMinor;
        }

        public void setAmountMinor(long amountMinor) {
            this.amountMinor = amountMinor;
        }

        public String getCurrency() {
            return currency;
        }

        public void setCurrency(String currency) {
            this.currency = currency;
        }

        public boolean isReusable() {
            return reusable;
        }

        public void setReusable(boolean reusable) {
            this.reusable = reusable;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String content) {
            this.content = content;
        }
    }
}
