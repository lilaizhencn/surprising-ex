package com.surprising.aeron.model;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.support.collection.StateMapSupport;
import java.util.*;

public final class CoreStateModels {
    private CoreStateModels() {}

    /** 一名用户某种资产的可用金额和冻结金额，用于冷状态导出、恢复与核对。 */
    public record AssetBalance(String asset, long availableUnits, long lockedUnits) {
        public AssetBalance {
            asset = normalizeAsset(asset);
            CoreGuards.rejectIf(
                    availableUnits < 0 || lockedUnits < 0, "balance units must not be negative");
        }

        public static String normalizeAsset(String value) {
            CoreGuards.rejectIf(CoreGuards.isBlank(value), "asset is required");
            String trimmed = value.trim();
            if (validAsset(trimmed)) return trimmed;
            String normalized = trimmed.toUpperCase(Locale.ROOT);
            if (!validAsset(normalized))
                throw new IllegalArgumentException("invalid asset: " + value);
            return normalized;
        }

        private static boolean validAsset(String value) {
            int length = value.length();
            if (length < 2 || length > 20) return false;
            for (int index = 0; index < length; index++) {
                char character = value.charAt(index);
                if (!(character >= 'A' && character <= 'Z' || character >= '0' && character <= '9'))
                    return false;
            }
            return true;
        }
    }

    /** 断线保护或倒计时撤单的查找键，用用户编号和币对范围定位一份定时撤单状态。 */
    public record CoreCancelAllAfterKey(long userId, String symbolScope)
            implements Comparable<CoreCancelAllAfterKey> {
        public CoreCancelAllAfterKey {
            CoreGuards.rejectIf(
                    userId <= 0 || CoreGuards.isBlank(symbolScope), "invalid cancel-all-after key");
        }

        @Override
        public int compareTo(CoreCancelAllAfterKey other) {
            int userOrder = Long.compare(userId, other.userId);
            return userOrder != 0 ? userOrder : symbolScope.compareTo(other.symbolScope);
        }
    }

    /** 一份倒计时撤单状态，保存适用范围、触发时刻和修订号。实际撤单由业务流程执行，这份记录用来恢复和展示进度。 */
    public record CoreCancelAllAfterState(
            long userId,
            String symbolScope,
            CoreCancelAllAfterStatus status,
            long triggerAtEpochMillis,
            long updatedAtEpochMillis,
            long revision) {
        private static final long CLAIM_LEASE_MILLIS = 30_000L;

        public CoreCancelAllAfterState {
            CoreGuards.rejectIf(
                    userId <= 0
                            || CoreGuards.isBlank(symbolScope)
                            || status == null
                            || triggerAtEpochMillis < 0
                            || updatedAtEpochMillis <= 0
                            || revision <= 0,
                    "invalid cancel-all-after view");
            CoreGuards.rejectIf(
                    status == CoreCancelAllAfterStatus.ACTIVE && triggerAtEpochMillis == 0,
                    "active cancel-all-after timer requires trigger time");
        }

        public CoreCancelAllAfterKey key() {
            return new CoreCancelAllAfterKey(userId, symbolScope);
        }

        public boolean claimableAt(long nowEpochMillis) {
            return (status == CoreCancelAllAfterStatus.ACTIVE
                            && triggerAtEpochMillis <= nowEpochMillis)
                    || (status == CoreCancelAllAfterStatus.TRIGGERING
                            && nowEpochMillis - updatedAtEpochMillis >= CLAIM_LEASE_MILLIS);
        }

        public CoreCancelAllAfterView view() {
            return new CoreCancelAllAfterView(
                    userId,
                    symbolScope,
                    status,
                    triggerAtEpochMillis,
                    updatedAtEpochMillis,
                    revision);
        }
    }

    /** 某个用户的一条手续费策略，可对所有币对或指定币对生效。构造器检查费率及时间范围，排序方法决定多条策略竞争时的先后顺序。 */
    public record CoreFeePolicyState(
            long policyId,
            long policyRevision,
            long userId,
            String instrumentId,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            int sourcePriority,
            boolean active,
            long effectiveFromEpochMillis,
            long expireAtEpochMillis)
            implements Comparable<CoreFeePolicyState> {
        public CoreFeePolicyState {
            instrumentId =
                    CoreGuards.isBlank(instrumentId) ? "" : InstrumentId.requireValid(instrumentId);
            if (policyId <= 0
                    || policyRevision <= 0
                    || userId <= 0
                    || makerFeeRatePpm < -1_000_000
                    || makerFeeRatePpm > 1_000_000
                    || takerFeeRatePpm < -1_000_000
                    || takerFeeRatePpm > 1_000_000
                    || makerFeeRatePpm > takerFeeRatePpm
                    || sourcePriority < 0
                    || effectiveFromEpochMillis <= 0
                    || expireAtEpochMillis < 0
                    || expireAtEpochMillis > 0 && expireAtEpochMillis <= effectiveFromEpochMillis) {
                throw new IllegalArgumentException("invalid core fee policy");
            }
        }

        public static CoreFeePolicyState from(UpsertFeePolicyCommand command) {
            return new CoreFeePolicyState(
                    command.policyId(),
                    command.policyRevision(),
                    command.userId(),
                    command.instrumentId(),
                    command.makerFeeRatePpm(),
                    command.takerFeeRatePpm(),
                    command.sourcePriority(),
                    command.active(),
                    command.effectiveFromEpochMillis(),
                    command.expireAtEpochMillis());
        }

        public boolean effective(
                long requestedUserId, String requestedSymbol, long clusterTimestamp) {
            return active
                    && userId == requestedUserId
                    && (instrumentId.isEmpty() || instrumentId.equals(requestedSymbol))
                    && effectiveFromEpochMillis <= clusterTimestamp
                    && (expireAtEpochMillis == 0 || expireAtEpochMillis > clusterTimestamp);
        }

        @Override
        public int compareTo(CoreFeePolicyState other) {
            int result = Integer.compare(sourcePriority, other.sourcePriority);
            if (result != 0) return result;
            result = Boolean.compare(instrumentId.isEmpty(), other.instrumentId.isEmpty());
            if (result != 0) return result;
            result = Long.compare(other.effectiveFromEpochMillis, effectiveFromEpochMillis);
            return result != 0 ? result : Long.compare(other.policyId, policyId);
        }
    }

    /** 用户杠杆配置的查找键，按用户、合约和全仓或逐仓模式区分，防止不同保证金模式共用一项设置。 */
    public record CoreLeverageKey(long userId, String instrumentId, CoreMarginMode marginMode)
            implements Comparable<CoreLeverageKey> {
        public CoreLeverageKey {
            instrumentId = InstrumentId.requireValid(instrumentId);
            CoreGuards.rejectIf(userId <= 0 || marginMode == null, "invalid leverage key");
        }

        @Override
        public int compareTo(CoreLeverageKey other) {
            int userComparison = Long.compare(userId, other.userId);
            if (userComparison != 0) return userComparison;
            int symbolComparison = instrumentId.compareTo(other.instrumentId);
            return symbolComparison != 0
                    ? symbolComparison
                    : marginMode.compareTo(other.marginMode);
        }
    }

    /** 某个币对一版不可变的行情记录，把标记价、指数价、远期价和最新成交价与行情序号一起保存，供风险判断和条件单扫描使用。 */
    public record CoreMarkPriceState(
            String instrumentId,
            long markPriceTicks,
            long indexPriceTicks,
            long forwardPriceTicks,
            long priceSequence,
            long generatedAtEpochMillis,
            long lastPriceTicks) {
        public CoreMarkPriceState(
                String instrumentId,
                long markPriceTicks,
                long indexPriceTicks,
                long forwardPriceTicks,
                long priceSequence,
                long generatedAtEpochMillis) {
            this(
                    instrumentId,
                    markPriceTicks,
                    indexPriceTicks,
                    forwardPriceTicks,
                    priceSequence,
                    generatedAtEpochMillis,
                    0);
        }

        public CoreMarkPriceState {
            instrumentId = InstrumentId.requireValid(instrumentId);
            CoreGuards.rejectIf(
                    markPriceTicks <= 0
                            || indexPriceTicks < 0
                            || forwardPriceTicks < 0
                            || lastPriceTicks < 0
                            || priceSequence <= 0
                            || generatedAtEpochMillis <= 0,
                    "invalid mark price state");
        }

        public CoreMarkPriceState(
                String instrumentId,
                long markPriceTicks,
                long priceSequence,
                long generatedAtEpochMillis) {
            this(instrumentId, markPriceTicks, 0, 0, priceSequence, generatedAtEpochMillis);
        }
    }

    /** 普通订单在 Core 中的状态。 */
    public enum CoreOrderStatus {
        OPEN,
        CANCELED,
        FILLED,
        REJECTED;

        public boolean terminal() {
            return this != OPEN;
        }
    }

    /** 用户在一个合约及持仓腿上的不可变持仓记录。数量带多空符号，金额用资产最小单位。记录用于状态查看和恢复，不在这里执行成交结算。 */
    public record CorePositionState(
            String instrumentId,
            String marginAsset,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            long signedQuantitySteps,
            long entryPriceTicks,
            long entryValueTicks,
            long realizedPnlUnits,
            long positionMarginUnits) {
        public CorePositionState {
            instrumentId = InstrumentId.requireValid(instrumentId);
            marginAsset = AssetBalance.normalizeAsset(marginAsset);
            CoreGuards.rejectIf(
                    marginMode == null || positionSide == null || positionMarginUnits < 0,
                    "position margin must not be negative");
            if (signedQuantitySteps == 0) {
                CoreGuards.rejectIf(
                        entryPriceTicks != 0 || entryValueTicks != 0 || positionMarginUnits != 0,
                        "flat position contains open-position state");
            } else if (entryPriceTicks <= 0 || entryValueTicks <= 0) {
                throw new IllegalArgumentException("open position is incomplete");
            }
        }

        public String key() {
            return positionSide == CorePositionSide.NET
                    ? instrumentId
                    : instrumentId + ':' + positionSide.name();
        }
    }

    /** 某次价格下对用户某个持仓腿的风险估值结果，保存当时权益、盈亏、维持保证金及风险比例，等级按固定阈值读取。 */
    public record CoreRiskSnapshot(
            long userId,
            String instrumentId,
            CorePositionSide positionSide,
            long priceSequence,
            long equityUnits,
            long unrealizedPnlUnits,
            long maintenanceMarginUnits,
            long marginRatioPpm) {
        public CoreRiskSnapshot {
            instrumentId = InstrumentId.requireValid(instrumentId);
            CoreGuards.rejectIf(
                    userId <= 0
                            || positionSide == null
                            || priceSequence <= 0
                            || maintenanceMarginUnits < 0
                            || marginRatioPpm < 0,
                    "invalid risk snapshot");
        }

        public CoreRiskStatus status() {
            return CoreRiskStatus.of(marginRatioPpm);
        }

        public String key() {
            return positionSide == CorePositionSide.NET
                    ? userId + ":" + instrumentId
                    : userId + ":" + instrumentId + ":" + positionSide.name();
        }
    }

    /** 可恢复的整份风险状态，汇总行情、估值、强平记录及每个币对的扫描游标。构造时把映射冻结并排序，不能把这些映射当作账户 Lane 的可变热状态直接修改。 */
    public record CoreRiskState(
            Map<String, CoreMarkPriceState> markPrices,
            Map<String, CoreRiskSnapshot> snapshots,
            Map<Long, CoreLiquidationState> liquidations,
            Map<String, RiskScan> scans,
            long nextLiquidationId,
            CoreRiskScanControlView scanControl,
            long marketRevision) {
        public CoreRiskState {
            CoreGuards.rejectIf(
                    markPrices == null
                            || snapshots == null
                            || liquidations == null
                            || scans == null
                            || marketRevision < 0
                            || nextLiquidationId <= 0
                            || scanControl == null,
                    "invalid risk state");
            markPrices = StateMapSupport.freezeSorted(markPrices);
            snapshots = StateMapSupport.freezeSorted(snapshots);
            liquidations = StateMapSupport.freezeSorted(liquidations);
            scans = StateMapSupport.freezeSorted(scans);
        }

        public static CoreRiskState empty() {
            return new CoreRiskState(
                    Map.of(), Map.of(), Map.of(), Map.of(), 1, defaultScanControl(), 0);
        }

        public static CoreRiskScanControlView defaultScanControl() {
            return new CoreRiskScanControlView(
                    1, "Aeron risk scan control", true, 25L, 64, "system", "default", 0);
        }

        /** 币对扫描的可恢复元数据。 */
        public record RiskScan(
                String instrumentId,
                int accountLaneId,
                long priceSequence,
                long scanStartPriceSequence,
                boolean riskComplete,
                boolean triggerComplete,
                int triggerPhase,
                long triggerPriceCursor,
                long triggerOrderCursor,
                long triggerUpperId,
                long triggerMarkPriceTicks,
                long triggerGeneratedAtEpochMillis,
                long triggerOcoOrderId,
                long triggerOcoCursor,
                long lastScheduledRevision,
                List<RiskLaneProgress> laneProgress) {
            public RiskScan {
                laneProgress = List.copyOf(laneProgress);
                if (laneProgress.size() > Long.SIZE
                        || accountLaneId < 0
                        || accountLaneId >= Long.SIZE
                        || !laneProgress.isEmpty() && accountLaneId >= laneProgress.size()
                        || priceSequence < 0
                        || scanStartPriceSequence < 0
                        || scanStartPriceSequence > priceSequence
                        || triggerPhase < 0
                        || triggerPriceCursor < 0
                        || triggerOrderCursor < 0
                        || triggerUpperId < 0
                        || triggerMarkPriceTicks < 0
                        || triggerGeneratedAtEpochMillis < 0
                        || triggerOcoOrderId < 0
                        || triggerOcoCursor < 0
                        || lastScheduledRevision < 0) {
                    throw new IllegalArgumentException("invalid risk scan");
                }
                instrumentId = CoreGuards.isBlank(instrumentId) ? "-" : instrumentId;
            }
        }
    }

    /** 风险估值给出的三档结论，具体分界由风险策略计算，状态本身不执行强平。 */
    public enum CoreRiskStatus {
        NORMAL,
        WARNING,
        LIQUIDATION;
        static final long WARNING_MARGIN_RATIO_PPM = 800_000L;
        static final long LIQUIDATION_MARGIN_RATIO_PPM = 1_000_000L;

        public static CoreRiskStatus of(long ratioPpm) {
            return ratioPpm >= LIQUIDATION_MARGIN_RATIO_PPM
                    ? LIQUIDATION
                    : ratioPpm >= WARNING_MARGIN_RATIO_PPM ? WARNING : NORMAL;
        }
    }

    /** 单个账户 Lane 可跨页继续的风险估值游标及累计值，外层列表下标就是 Lane 编号。Owner 收到账户任务完成后提交它。 */
    public record RiskLaneProgress(
            long lastUserId,
            boolean complete,
            long userId,
            int phase,
            String positionCursor,
            long reservationCursor,
            long unrealizedPnlUnits,
            long maintenanceMarginUnits,
            long isolatedMarginUnits,
            long isolatedReservationUnits,
            long userRevision,
            long marketRevision) {
        public RiskLaneProgress(
                long lastUserId,
                boolean complete,
                long userId,
                int phase,
                String positionCursor,
                long reservationCursor,
                long unrealizedPnlUnits,
                long maintenanceMarginUnits,
                long isolatedMarginUnits,
                long isolatedReservationUnits) {
            this(
                    lastUserId,
                    complete,
                    userId,
                    phase,
                    positionCursor,
                    reservationCursor,
                    unrealizedPnlUnits,
                    maintenanceMarginUnits,
                    isolatedMarginUnits,
                    isolatedReservationUnits,
                    0,
                    0);
        }

        public RiskLaneProgress {
            if (userRevision < 0
                    || marketRevision < 0
                    || lastUserId < 0
                    || userId < 0
                    || phase < 0
                    || phase > 2
                    || reservationCursor < 0
                    || maintenanceMarginUnits < 0
                    || isolatedMarginUnits < 0
                    || isolatedReservationUnits < 0
                    || complete && userId != 0)
                throw new IllegalArgumentException("invalid risk Lane progress");
            positionCursor = CoreGuards.isBlank(positionCursor) ? "-" : positionCursor;
        }
    }
}
