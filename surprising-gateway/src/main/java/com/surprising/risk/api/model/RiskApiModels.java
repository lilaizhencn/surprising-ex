package com.surprising.risk.api.model;

import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.api.model.TradingApiModels.*;

import java.time.Instant;
import java.util.List;

public final class RiskApiModels {
    private RiskApiModels() {}

    public record LiquidationCandidateQueryResponse(
            int count,
            List<LiquidationCandidateResponse> candidates,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {
    }

    /** 已提交候选事实；snapshotId及四项风险指标来自当前Core快照，缺失时为null，不代表候选发生时的风险值。 */
    public record LiquidationCandidateResponse(
            long candidateId,
            Long snapshotId,
            long userId,
            String instrumentId,
            MarginMode marginMode,
            PositionSide positionSide,
            String accountType,
            String settleAsset,
            long signedQuantitySteps,
            Long markPriceTicks,
            Long equityUnits,
            Long maintenanceMarginUnits,
            Long marginRatioPpm,
            LiquidationCandidateStatus status,
            Instant eventTime) {}

    public enum LiquidationCandidateStatus {
        NEW,
        PROCESSING,
        COMPLETED,
        CANCELED
    }

    public record RiskAccountSnapshotResponse(
            long snapshotId,
            long userId,
            String accountType,
            String settleAsset,
            long walletBalanceUnits,
            long unrealizedPnlUnits,
            long equityUnits,
            long maintenanceMarginUnits,
            long marginRatioPpm,
            RiskStatus status,
            Instant eventTime) {

        public RiskAccountSnapshotResponse {
            Guards.requireNonBlank(accountType, "accountType is required");
            accountType = accountType.trim().toUpperCase();
        }
    }

    public record RiskPositionQueryResponse(
            int count,
            List<RiskPositionSnapshotResponse> positions) {
    }

    public record RiskPositionSnapshotResponse(
            long snapshotId,
            long userId,
            String instrumentId,
            MarginMode marginMode,
            PositionSide positionSide,
            String settleAsset,
            long signedQuantitySteps,
            long entryPriceTicks,
            long markPriceTicks,
            long notionalUnits,
            long unrealizedPnlUnits,
            long maintenanceMarginUnits,
            long positionMarginUnits,
            long marginRatioPpm,
            RiskStatus status,
            Instant eventTime,
            Long liquidationPriceTicks) {

        public RiskPositionSnapshotResponse {
            marginMode = MarginMode.defaultIfNull(marginMode);
            positionSide = PositionSide.defaultIfNull(positionSide);
        }
    }

    public enum RiskStatus {
        NORMAL,
        WARNING,
        LIQUIDATION
    }
}
