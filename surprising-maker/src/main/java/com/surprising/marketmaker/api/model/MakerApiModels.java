package com.surprising.marketmaker.api.model;

import com.surprising.product.api.ProductLine;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

public final class MakerApiModels {
    private MakerApiModels() {}

    public record MarketMakerRunRequest(
            @Size(max = 64) String strategyId,
            @Size(max = 64) String instrumentId,
            ProductLine productLine) {

        public MarketMakerRunRequest(String strategyId, String instrumentId) {
            this(strategyId, instrumentId, null);
        }
    }

    public record MarketMakerStrategyQueryResponse(
            int count,
            List<MarketMakerStrategyResponse> strategies) {
    }

    public record MarketMakerStrategyResponse(
            String strategyId,
            ProductLine productLine,
            List<String> instrumentIds,
            List<Long> accountIds,
            MarketMakerStrategyStatus status,
            boolean configuredEnabled,
            boolean runtimePaused,
            long cycleSequence,
            long submittedOrders,
            long canceledOrders,
            long rejectedOrders,
            long skippedCycles,
            String lastError,
            Instant lastCycleTime) {

        public MarketMakerStrategyResponse(String strategyId,
                                           List<String> instrumentIds,
                                           List<Long> accountIds,
                                           MarketMakerStrategyStatus status,
                                           boolean configuredEnabled,
                                           boolean runtimePaused,
                                           long cycleSequence,
                                           long submittedOrders,
                                           long canceledOrders,
                                           long rejectedOrders,
                                           long skippedCycles,
                                           String lastError,
                                           Instant lastCycleTime) {
            this(strategyId, ProductLine.LINEAR_PERPETUAL, instrumentIds, accountIds, status, configuredEnabled,
                    runtimePaused, cycleSequence, submittedOrders, canceledOrders, rejectedOrders, skippedCycles,
                    lastError, lastCycleTime);
        }
    }

    public enum MarketMakerStrategyStatus {
        RUNNING,
        PAUSED,
        DISABLED,
        DEGRADED
    }
}
