package com.surprising.trading.order.config;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.time.Duration;
import lombok.Getter;
import lombok.Setter;

@Getter
public class TradingOrderProperties {
    /** 必须由部署配置显式指定，禁止缺省落到永续产品线。 */
    @Setter private ProductLine productLine;

    @Setter private volatile Risk risk = new Risk();
    @Setter private volatile Algo algo = new Algo();
    private Aeron aeron = new Aeron();

    public void setAeron(Aeron aeron) {
        this.aeron = aeron == null ? new Aeron() : aeron;
    }

    @Getter
    public static class Aeron {
        private java.util.List<String> hostnames =
                java.util.List.of("localhost", "localhost", "localhost");
        private String egressHostname = "localhost";
        private Duration responseTimeout = Duration.ofSeconds(5);
        private int clientConnections = 4;
        private int nodeId;

        public void setHostnames(java.util.List<String> hostnames) {
            if (hostnames == null
                    || (hostnames.size() != 1 && hostnames.size() != 3)
                    || hostnames.stream().anyMatch(value -> Guards.isBlank(value))) {
                throw new IllegalArgumentException(
                        "aeron hostnames must contain one or three non-blank members");
            }
            this.hostnames = java.util.List.copyOf(hostnames);
        }

        public void setEgressHostname(String egressHostname) {
            Guards.requireNonBlank(egressHostname, "aeron egress hostname is required");
            this.egressHostname = egressHostname.trim();
        }

        public void setResponseTimeout(Duration responseTimeout) {
            Guards.rejectIf(
                    responseTimeout == null
                            || responseTimeout.isZero()
                            || responseTimeout.isNegative(),
                    "aeron response timeout must be positive");
            this.responseTimeout = responseTimeout;
        }

        public void setClientConnections(int clientConnections) {
            Guards.rejectIf(
                    clientConnections < 1 || clientConnections > 64,
                    "aeron client connections must be in [1,64]");
            this.clientConnections = clientConnections;
        }

        public void setNodeId(int nodeId) {
            Guards.rejectIf(nodeId < 0 || nodeId > 1023, "order nodeId must be in [0,1023]");
            this.nodeId = nodeId;
        }
    }

    @Getter
    @Setter
    public static class Risk {
        private long marketMaxSlippagePpm = 10_000L;
        private long marketMaxMarkAgeMs = 5_000L;
        private boolean limitPriceProtectionEnabled;
        private long limitPriceBandPpm = 50_000L;
        private long limitPricePassiveBandPpm = 500_000L;
        private long limitPriceMaxMarkAgeMs = 5_000L;

        public com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderProtection protection() {
            return new com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderProtection(
                    marketMaxSlippagePpm,
                    marketMaxMarkAgeMs,
                    limitPriceProtectionEnabled,
                    limitPriceBandPpm,
                    limitPriceMaxMarkAgeMs);
        }
    }

    @Getter
    public static class Algo {
        @Setter private boolean enabled = true;
        @Setter private int claimBatchSize = 100;
        @Setter private long scanDelayMs = 250L;
        @Setter private long minIntervalSeconds = 1L;
        @Setter private long maxIntervalSeconds = 86_400L;
        @Setter private long minDurationSeconds = 5L;
        @Setter private long maxDurationSeconds = 86_400L;
        private Duration claimLease = Duration.ofSeconds(30);

        public void setClaimLease(Duration claimLease) {
            Guards.rejectIf(
                    claimLease == null || claimLease.isZero() || claimLease.isNegative(),
                    "algo claim lease must be positive");
            this.claimLease = claimLease;
        }
    }
}
