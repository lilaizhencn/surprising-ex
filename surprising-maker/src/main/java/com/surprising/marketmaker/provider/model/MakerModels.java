package com.surprising.marketmaker.provider.model;

import com.surprising.marketmaker.provider.config.MarketMakerProperties;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;

public final class MakerModels {
    private MakerModels() {}

    public record DesiredQuote(OrderSide side, int level, long priceTicks, long quantitySteps) {}

    /** One third-party taker print, already scaled into this instrument's ticks and steps. */
    public record ExternalTrade(
            String tradeId,
            OrderSide takerSide,
            long priceTicks,
            long quantitySteps,
            Instant receivedAt) {
        public ExternalTrade {
            if (takerSide == null || priceTicks <= 0 || quantitySteps <= 0 || receivedAt == null) {
                throw new IllegalArgumentException(
                        "external trade requires a side, price, quantity and time");
            }
        }
    }

    /** 诊断日志的原生时间/序号分页，Controller负责文本绑定。 */
    public record MarketMakerRunEventPageQuery(
            int limit, Instant afterTime, long afterId, boolean descending) {}

    /**
     * YAML-initialized, process-local administrator-owned strategy, including identity and all
     * per-strategy quote parameters.
     */
    public record MarketMakerStrategyDefinition(
            String strategyId,
            ProductLine productLine,
            boolean enabled,
            List<Long> accountIds,
            List<String> instrumentIds,
            long baseQuantitySteps,
            MarginMode marginMode,
            long spreadTicks,
            long levelSpacingTicks,
            long maxInventorySteps,
            long maxInventorySkewPpm,
            int orderLevels,
            long initialAnchorPriceTicks,
            long version) {
        public MarketMakerStrategyDefinition {
            if (strategyId == null || !strategyId.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}"))
                throw new IllegalArgumentException(
                        "strategyId must contain 1-64 letters, digits, underscores or hyphens");
            Guards.rejectIf(
                    productLine == null || marginMode == null,
                    "productLine and marginMode are required");
            if (Guards.isEmpty(accountIds)
                    || accountIds.size() > 64
                    || accountIds.stream().anyMatch(id -> id == null || id <= 0)
                    || accountIds.stream().distinct().count() != accountIds.size())
                throw new IllegalArgumentException(
                        "accountIds requires 1-64 unique positive account IDs");
            if (Guards.isEmpty(instrumentIds)
                    || instrumentIds.size() > 64
                    || instrumentIds.stream()
                            .anyMatch(id -> id == null || !id.matches("[1-9][0-9]{0,9}"))
                    || instrumentIds.stream().distinct().count() != instrumentIds.size())
                throw new IllegalArgumentException(
                        "instrumentIds requires 1-64 unique permanent instrument IDs");
            instrumentIds.forEach(com.surprising.product.api.utils.InstrumentIds::parse);
            accountIds = List.copyOf(accountIds);
            instrumentIds = List.copyOf(instrumentIds);
            if (baseQuantitySteps <= 0
                    || spreadTicks < 0
                    || levelSpacingTicks < 0
                    || maxInventorySteps < 0
                    || maxInventorySkewPpm < 0
                    || maxInventorySkewPpm > 1_000_000
                    || orderLevels < 1
                    || orderLevels > 50
                    || initialAnchorPriceTicks < 0
                    || version < 0)
                throw new IllegalArgumentException(
                        "invalid maker quantity, spread, inventory, levels or version");
        }

        public MarketMakerProperties.Strategy strategy() {
            var value = new MarketMakerProperties.Strategy();
            value.setStrategyId(strategyId);
            value.setProductLine(productLine);
            value.setEnabled(enabled);
            value.setAccountIds(accountIds);
            value.setInstrumentIds(instrumentIds);
            value.setBaseQuantitySteps(baseQuantitySteps);
            value.setMarginMode(marginMode);
            value.setSpreadTicks(spreadTicks);
            value.setLevelSpacingTicks(levelSpacingTicks);
            value.setMaxInventorySteps(maxInventorySteps);
            value.setMaxInventorySkewPpm(maxInventorySkewPpm);
            value.setOrderLevels(orderLevels);
            value.setInitialAnchorPriceTicks(initialAnchorPriceTicks);
            return value;
        }
    }

    public record QuotePlan(
            long anchorPriceTicks,
            long signedPositionSteps,
            List<DesiredQuote> quotes,
            int suppressedDuplicateQuotes) {}

    public record ReferenceOrderBookLevel(long priceTicks, long quantitySteps) {}

    public record ReferenceOrderBookSnapshot(
            String source,
            String transport,
            String instrumentId,
            List<ReferenceOrderBookLevel> bids,
            List<ReferenceOrderBookLevel> asks,
            Instant receivedAt) {
        public ReferenceOrderBookSnapshot(
                String source,
                String instrumentId,
                List<ReferenceOrderBookLevel> bids,
                List<ReferenceOrderBookLevel> asks,
                Instant receivedAt) {
            this(source, "REST", instrumentId, bids, asks, receivedAt);
        }

        public ReferenceOrderBookSnapshot {
            transport = Guards.isBlank(transport) ? "UNKNOWN" : transport.trim().toUpperCase();
            bids = bids == null ? List.of() : List.copyOf(bids);
            asks = asks == null ? List.of() : List.copyOf(asks);
        }

        public boolean hasTwoSidedDepth() {
            return bestBidTicks() > 0 && bestAskTicks() > bestBidTicks();
        }

        public long bestBidTicks() {
            return bids.isEmpty() ? 0L : bids.get(0).priceTicks();
        }

        public long bestAskTicks() {
            return asks.isEmpty() ? 0L : asks.get(0).priceTicks();
        }

        public long midPriceTicks() {
            long bestBid = bestBidTicks();
            long bestAsk = bestAskTicks();
            if (bestBid > 0 && bestAsk > bestBid) {
                return (bestBid + bestAsk) / 2L;
            }
            return 0L;
        }

        public long spreadTicks() {
            long bestBid = bestBidTicks();
            long bestAsk = bestAskTicks();
            return bestBid > 0 && bestAsk > bestBid ? bestAsk - bestBid : 0L;
        }
    }

    public record StrategyConfigOverride(
            String strategyId,
            ProductLine productLine,
            Boolean enabled,
            Long baseQuantitySteps,
            MarginMode marginMode,
            Long spreadTicks,
            Long levelSpacingTicks,
            Long maxInventorySteps,
            Long maxInventorySkewPpm,
            Integer orderLevels,
            String updatedByAdminUserId,
            String reason,
            Instant updatedAt,
            long version) {
        public boolean hasParameterOverride() {
            return enabled != null
                    || baseQuantitySteps != null
                    || marginMode != null
                    || spreadTicks != null
                    || levelSpacingTicks != null
                    || maxInventorySteps != null
                    || maxInventorySkewPpm != null
                    || orderLevels != null;
        }
    }
}
