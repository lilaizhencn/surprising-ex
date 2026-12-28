package com.surprising.liquidation.provider.config;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import lombok.Getter;

@Getter
public class LiquidationProperties {
    private ProductLine productLine = ProductLine.LINEAR_PERPETUAL;
    private volatile Coordinator coordinator = new Coordinator();
    private volatile Execution execution = new Execution();

    public void setProductLine(ProductLine value) {
        productLine = value == null ? ProductLine.LINEAR_PERPETUAL : value;
    }

    public void setCoordinator(Coordinator value) {
        coordinator = value == null ? new Coordinator() : value;
    }

    public void setExecution(Execution value) {
        execution = value == null ? new Execution() : value;
    }

    @Getter
    public static class Coordinator {
        private long delayMs = 25;
        private int workBatchSize = 256;
        private int maxPagesPerRun = 8;
        private int maxWorkBytes = 1_048_576;

        public void setDelayMs(long value) {
            Guards.rejectIf(value < 1, "coordinator.delay-ms must be positive");
            delayMs = value;
        }

        public void setWorkBatchSize(int value) {
            Guards.rejectIf(
                    value < 1 || value > 1_000, "coordinator.work-batch-size must be in [1,1000]");
            workBatchSize = value;
        }

        public void setMaxPagesPerRun(int value) {
            Guards.rejectIf(
                    value < 1 || value > 1_000,
                    "coordinator.max-pages-per-run must be in [1,1000]");
            maxPagesPerRun = value;
        }

        public void setMaxWorkBytes(int value) {
            Guards.rejectIf(
                    value < 256 || value > 1_048_576,
                    "coordinator.max-work-bytes must be in [256,1048576]");
            maxWorkBytes = value;
        }
    }

    @Getter
    public static class Execution {
        private boolean enabled = true;
        private long liquidationFeeRatePpm = 3_000;
        private boolean bookAuctionEnabled = true;
        private long bookAuctionPriceBandBps = 200;
        private long takeoverAccountUserId = 0L;

        public void setEnabled(boolean value) {
            enabled = value;
        }

        public void setLiquidationFeeRatePpm(long value) {
            Guards.rejectIf(
                    value < 0 || value > 1_000_000,
                    "liquidation-fee-rate-ppm must be in [0,1000000]");
            liquidationFeeRatePpm = value;
        }

        public void setBookAuctionEnabled(boolean value) {
            bookAuctionEnabled = value;
        }

        public void setBookAuctionPriceBandBps(long value) {
            Guards.rejectIf(
                    value < 0 || value > 5_000,
                    "book-auction-price-band-bps must be in [0,5000]");
            bookAuctionPriceBandBps = value;
        }

        public void setTakeoverAccountUserId(long value) {
            Guards.rejectIf(value < 0, "takeover-account-user-id must be non-negative");
            takeoverAccountUserId = value;
        }
    }
}
