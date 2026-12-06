package com.surprising.gateway.provider.config;

import static com.surprising.gateway.provider.config.ConfigValues.positive;

import java.math.BigDecimal;
import java.time.Duration;
import lombok.Getter;
import lombok.Setter;

public final class GatewayCustodyProperties {
    private GatewayCustodyProperties() {}

    @Getter
    public static class CustodyWallet {
        @Setter private boolean enabled = false;
        @Setter private String baseUrl = "http://localhost:8002";
        @Setter private String apiKey = "";
        @Setter private String apiSecret = "";
        @Setter private String webhookSecret = "";
        private Duration requestTimeout = Duration.ofSeconds(10);

        public void setRequestTimeout(Duration v) {
            requestTimeout = positive(v, Duration.ofSeconds(10));
        }
    }

    @Getter
    public static class Withdrawal {
        @Setter private BigDecimal singleApprovalThresholdUsdt = new BigDecimal("10000");
        @Setter private BigDecimal dailyLimitUsdt = new BigDecimal("50000");
        private Duration valuationMaxAge = Duration.ofSeconds(30);
        private Duration failureReconciliationDelay = Duration.ofSeconds(30);

        public void setValuationMaxAge(Duration v) {
            valuationMaxAge = positive(v, Duration.ofSeconds(30));
        }

        public void setFailureReconciliationDelay(Duration v) {
            failureReconciliationDelay = positive(v, Duration.ofSeconds(30));
        }
    }

    @Getter
    public static class ProductTransfer {
        private Duration reconciliationDelay = Duration.ofSeconds(5);
        private int reconciliationBatchSize = 100;
        private BigDecimal verificationThresholdUsdt = new BigDecimal("10000");

        public void setReconciliationDelay(Duration v) {
            reconciliationDelay = positive(v, Duration.ofSeconds(5));
        }

        public void setReconciliationBatchSize(int v) {
            reconciliationBatchSize = v <= 0 ? 100 : Math.min(v, 1000);
        }

        public void setVerificationThresholdUsdt(BigDecimal v) {
            verificationThresholdUsdt = v == null || v.signum() < 0 ? new BigDecimal("10000") : v;
        }
    }
}
