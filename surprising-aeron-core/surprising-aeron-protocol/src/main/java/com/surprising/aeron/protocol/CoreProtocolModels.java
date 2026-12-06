package com.surprising.aeron.protocol;

import com.surprising.product.api.ProductLine;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class CoreProtocolModels {
    private CoreProtocolModels() {}

    public record AdjustInsuranceFundCommand(String asset, long deltaUnits) {
        public AdjustInsuranceFundCommand {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(asset) || deltaUnits == 0,
                    "invalid insurance fund adjustment");
            asset = asset.trim().toUpperCase();
            if (!asset.matches("[A-Z0-9]{2,20}"))
                throw new IllegalArgumentException("invalid insurance fund asset");
        }
    }

    public record AdjustPositionMarginCommand(
            String instrumentId, CorePositionSide positionSide, long amountUnits) {
        public AdjustPositionMarginCommand {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(instrumentId) || positionSide == null || amountUnits == 0,
                    "invalid position margin adjustment");
        }
    }

    public record ApplyFundingCommand(
            long settlementId,
            String instrumentId,
            long fundingRatePpm,
            long cursorUserId,
            int maxUsers) {
        public static final int DEFAULT_MAX_USERS = 256;

        public ApplyFundingCommand(long settlementId, String instrumentId, long fundingRatePpm) {
            this(settlementId, instrumentId, fundingRatePpm, 0, DEFAULT_MAX_USERS);
        }

        public ApplyFundingCommand {
            CoreGuards.rejectIf(
                    settlementId <= 0
                            || CoreGuards.isBlank(instrumentId)
                            || Math.absExact(fundingRatePpm) > 1_000_000
                            || cursorUserId < 0
                            || maxUsers < 1
                            || maxUsers > 4096,
                    "invalid funding command");
        }
    }

    public record ApplyMarkPriceCommand(
            String instrumentId,
            long markPriceTicks,
            long indexPriceTicks,
            long forwardPriceTicks,
            long priceSequence,
            long generatedAtEpochMillis,
            long lastPriceTicks) {
        public ApplyMarkPriceCommand(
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

        public ApplyMarkPriceCommand {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(instrumentId)
                            || markPriceTicks <= 0
                            || indexPriceTicks < 0
                            || forwardPriceTicks < 0
                            || lastPriceTicks < 0
                            || priceSequence <= 0
                            || generatedAtEpochMillis <= 0,
                    "invalid mark price command");
        }

        public ApplyMarkPriceCommand(
                String instrumentId,
                long markPriceTicks,
                long priceSequence,
                long generatedAtEpochMillis) {
            this(instrumentId, markPriceTicks, 0, 0, priceSequence, generatedAtEpochMillis);
        }
    }

    public record BalanceAdjustmentCommand(String asset, long deltaUnits) {
        public BalanceAdjustmentCommand {
            // 零金额用于以原指令身份建立账户记录，不增加或扣减资金。
            CoreGuards.rejectIf(CoreGuards.isBlank(asset), "balance adjustment requires asset");
        }
    }

    public enum CommandSource {
        GATEWAY(1),
        KAFKA_INPUT_BRIDGE(2),
        SCHEDULER(3),
        OPERATIONS(4),
        RECOVERY_TOOL(5);
        private static final CommandSource[] BY_WIRE_CODE;

        static {
            CommandSource[] constants = values();
            int max = 0;
            for (CommandSource value : constants) max = Math.max(max, value.wireCode);
            BY_WIRE_CODE = new CommandSource[max + 1];
            for (CommandSource value : constants) {
                if (value.wireCode < 0 || BY_WIRE_CODE[value.wireCode] != null) {
                    throw new ExceptionInInitializerError("duplicate or negative wire code");
                }
                BY_WIRE_CODE[value.wireCode] = value;
            }
        }

        private final int wireCode;

        CommandSource(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public static CommandSource fromWireCode(int wireCode) {
            if (wireCode >= 0 && wireCode < BY_WIRE_CODE.length) {
                CommandSource value = BY_WIRE_CODE[wireCode];
                if (value != null) return value;
            }
            throw new ProtocolException("unsupported command source: " + wireCode);
        }
    }

    public record CompleteTransferCommand(long transferId) {
        public CompleteTransferCommand {
            CoreGuards.rejectIf(transferId <= 0, "transferId must be positive");
        }
    }

    public record ContinueRiskScanCommand(int maxUsers) {
        public static final int DEFAULT_MAX_USERS = 1_024;

        public ContinueRiskScanCommand {
            CoreGuards.rejectIf(maxUsers <= 0 || maxUsers > 4096, "invalid risk scan batch size");
        }
    }

    public record CoreAdlCandidateView(
            long userId,
            String instrumentId,
            String asset,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            long signedQuantitySteps,
            long entryPriceTicks,
            long markPriceTicks,
            long markPriceSequence,
            long notionalUnits,
            long unrealizedProfitUnits,
            long marginUnits,
            long profitRatePpm,
            long effectiveLeveragePpm,
            long priorityScorePpm) {}

    /**
     * 父单查询事实：childOrderIds 只包含已经关联的子单。 pendingClosedChildId 是已退休但尚未关联的子单，其成交量已计入
     * executedQuantitySteps。
     */
    public record CoreAlgoOrderView(
            long algoOrderId,
            long userId,
            String clientAlgoOrderId,
            String instrumentId,
            int algoTypeCode,
            CoreOrderSide side,
            long priceTicks,
            long quantitySteps,
            long childQuantitySteps,
            long intervalSeconds,
            long durationSeconds,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            boolean reduceOnly,
            CoreTimeInForce timeInForce,
            int statusCode,
            long currentOrderId,
            String rejectReason,
            long startAtEpochMillis,
            long nextSliceAtEpochMillis,
            long createdAtEpochMillis,
            long updatedAtEpochMillis,
            long revision,
            List<Long> childOrderIds,
            long executedQuantitySteps,
            long activeQuantitySteps,
            int activeChildOrderCount,
            long pendingClosedChildId) {
        public CoreAlgoOrderView {
            if (algoTypeCode == CoreAlgoOrderCommand.TWAP_TYPE_CODE)
                timeInForce = CoreTimeInForce.IOC;
            if (algoTypeCode == CoreAlgoOrderCommand.ICEBERG_TYPE_CODE) intervalSeconds = 0;
            clientAlgoOrderId = Objects.requireNonNullElse(clientAlgoOrderId, "");
            rejectReason = Objects.requireNonNullElse(rejectReason, "");
            childOrderIds = List.copyOf(childOrderIds);
            if (algoOrderId <= 0
                    || userId <= 0
                    || CoreGuards.isBlank(instrumentId)
                    || algoTypeCode < 0
                    || side == null
                    || quantitySteps <= 0
                    || childQuantitySteps <= 0
                    || algoTypeCode != CoreAlgoOrderCommand.ICEBERG_TYPE_CODE
                            && intervalSeconds <= 0
                    || durationSeconds <= 0
                    || marginMode == null
                    || positionSide == null
                    || timeInForce == null
                    || statusCode < 0
                    || startAtEpochMillis <= 0
                    || createdAtEpochMillis <= 0
                    || updatedAtEpochMillis <= 0
                    || revision < 0
                    || executedQuantitySteps < 0
                    || activeQuantitySteps < 0
                    || activeChildOrderCount < 0
                    || pendingClosedChildId < 0) {
                throw new IllegalArgumentException("invalid algo order view");
            }
        }
    }

    public record CoreBalanceView(String asset, long availableUnits, long lockedUnits) {}

    public record CoreBookLevelView(
            String instrumentId,
            CoreOrderSide side,
            long priceTicks,
            long quantitySteps,
            long orderCount) {
        public CoreBookLevelView {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(instrumentId)
                            || side == null
                            || priceTicks <= 0
                            || quantitySteps <= 0
                            || orderCount <= 0,
                    "invalid Core book level view");
        }
    }

    public enum CoreCancelAllAfterAction {
        SET(1),
        CLAIM(2),
        COMPLETE(3),
        RETRY(4);
        private final int wireCode;

        CoreCancelAllAfterAction(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public static CoreCancelAllAfterAction fromWireCode(int wireCode) {
            return Arrays.stream(values())
                    .filter(value -> value.wireCode == wireCode)
                    .findFirst()
                    .orElseThrow(() ->
                            new ProtocolException(
                                    "unsupported cancel-all-after action: " + wireCode));
        }
    }

    public record CoreCancelAllAfterCommand(
            CoreCancelAllAfterAction action,
            String symbolScope,
            long countdownMillis,
            long expectedRevision,
            long updatedAtEpochMillis) {
        public static CoreCancelAllAfterCommand set(String scope, long countdown, long now) {
            return new CoreCancelAllAfterCommand(
                    CoreCancelAllAfterAction.SET, scope, countdown, 0, now);
        }

        public static CoreCancelAllAfterCommand claim(String scope, long revision, long now) {
            return new CoreCancelAllAfterCommand(
                    CoreCancelAllAfterAction.CLAIM, scope, 0, revision, now);
        }

        public static CoreCancelAllAfterCommand complete(String scope, long revision, long now) {
            return new CoreCancelAllAfterCommand(
                    CoreCancelAllAfterAction.COMPLETE, scope, 0, revision, now);
        }

        public static CoreCancelAllAfterCommand retry(String scope, long revision, long now) {
            return new CoreCancelAllAfterCommand(
                    CoreCancelAllAfterAction.RETRY, scope, 0, revision, now);
        }

        public CoreCancelAllAfterCommand {
            CoreGuards.rejectIf(
                    action == null || CoreGuards.isBlank(symbolScope) || updatedAtEpochMillis <= 0,
                    "invalid cancel-all-after command");
            switch (action) {
                case SET -> {
                    CoreGuards.rejectIf(countdownMillis < 0, "invalid cancel-all-after timer");
                    expectedRevision = 0;
                }
                case CLAIM, RETRY, COMPLETE -> {
                    CoreGuards.rejectIf(expectedRevision < 0, "invalid cancel-all-after revision");
                    countdownMillis = 0;
                }
            }
        }
    }

    public enum CoreCancelAllAfterStatus {
        DISABLED(0),
        ACTIVE(1),
        TRIGGERING(2),
        TRIGGERED(3);
        private final int wireCode;

        CoreCancelAllAfterStatus(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public static CoreCancelAllAfterStatus fromWireCode(int wireCode) {
            return Arrays.stream(values())
                    .filter(value -> value.wireCode == wireCode)
                    .findFirst()
                    .orElseThrow(() ->
                            new ProtocolException(
                                    "unsupported cancel-all-after status: " + wireCode));
        }
    }

    public record CoreCancelAllAfterView(
            long userId,
            String symbolScope,
            CoreCancelAllAfterStatus status,
            long triggerAtEpochMillis,
            long updatedAtEpochMillis,
            long revision) {
        public CoreCancelAllAfterView {
            CoreGuards.rejectIf(
                    userId <= 0
                            || CoreGuards.isBlank(symbolScope)
                            || status == null
                            || triggerAtEpochMillis < 0
                            || updatedAtEpochMillis <= 0
                            || revision <= 0,
                    "invalid cancel-all-after view");
        }
    }

    public record CoreCommandResultView(
            List<CoreOrderStateView> orders, List<CoreExecutionView> executions) {
        public CoreCommandResultView {
            orders = orders == null ? List.of() : List.copyOf(orders);
            executions = executions == null ? List.of() : List.copyOf(executions);
        }
    }

    public record CoreExecutionView(
            long takerOrderId,
            long makerOrderId,
            long takerUserId,
            long makerUserId,
            long priceTicks,
            long quantitySteps) {
        public CoreExecutionView {
            CoreGuards.rejectIf(
                    takerOrderId <= 0
                            || makerOrderId <= 0
                            || takerOrderId == makerOrderId
                            || takerUserId <= 0
                            || makerUserId <= 0
                            || priceTicks <= 0
                            || quantitySteps <= 0,
                    "invalid execution view");
        }
    }

    public record CoreFundingPaymentView(
            long settlementId,
            long userId,
            String instrumentId,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            String asset,
            long signedQuantitySteps,
            long notionalUnits,
            long fundingRatePpm,
            long amountUnits) {
        public CoreFundingPaymentView {
            if (settlementId <= 0
                    || userId <= 0
                    || CoreGuards.isBlank(instrumentId)
                    || marginMode == null
                    || positionSide == null
                    || CoreGuards.isBlank(asset)
                    || signedQuantitySteps == 0
                    || notionalUnits < 0
                    || fundingRatePpm == 0
                    || amountUnits == 0) {
                throw new IllegalArgumentException("invalid core funding payment");
            }
        }
    }

    public record CoreFundingProgressView(
            long settlementId, boolean complete, long nextCursorUserId, int processedUsers) {
        public CoreFundingProgressView {
            CoreGuards.rejectIf(
                    settlementId < 0
                            || nextCursorUserId < 0
                            || processedUsers < 0
                            || processedUsers > 4096
                            || (complete && nextCursorUserId != 0),
                    "invalid funding progress");
        }
    }

    /** Authoritative instrument gate. A task retains ownership until explicitly released. */
    public record CoreInstrumentMaintenance(long taskId, Mode mode, long settlementPriceTicks) {
        public enum Mode {
            TRADING,
            REDUCE_ONLY,
            HALTED,
            SETTLEMENT,
            CLOSED
        }

        public static final CoreInstrumentMaintenance TRADING =
                new CoreInstrumentMaintenance(0, Mode.TRADING, 0);

        public CoreInstrumentMaintenance {
            if (mode == null
                    || taskId < 0
                    || settlementPriceTicks < 0
                    || (mode != Mode.TRADING && taskId == 0)
                    || (mode == Mode.TRADING && (taskId != 0 || settlementPriceTicks != 0))
                    || ((mode == Mode.SETTLEMENT || mode == Mode.CLOSED)
                            != (settlementPriceTicks > 0))) {
                throw new IllegalArgumentException("invalid instrument maintenance state");
            }
        }
    }

    /** 衍生品的保证金、杠杆和持仓限额。现货不创建或保存此配置。 */
    public record CoreInstrumentRiskLimits(
            long initialMarginRatePpm,
            long maxLeveragePpm,
            long maxPositionNotionalUnits,
            long userOpenInterestLimitRatePpm,
            long userOpenInterestLimitFloorUnits,
            List<CoreRiskLimitBracket> riskLimitBrackets) {
        public CoreInstrumentRiskLimits {
            CoreGuards.rejectIf(
                    initialMarginRatePpm <= 0
                            || maxPositionNotionalUnits <= 0
                            || userOpenInterestLimitRatePpm < 0
                            || userOpenInterestLimitFloorUnits <= 0
                            || riskLimitBrackets == null
                            || riskLimitBrackets.isEmpty(),
                    "invalid instrument risk limits");
            riskLimitBrackets = List.copyOf(riskLimitBrackets);
            long previousCap = 0;
            for (CoreRiskLimitBracket bracket : riskLimitBrackets) {
                CoreGuards.rejectIf(
                        bracket.notionalCapUnits() <= previousCap,
                        "risk limit bracket caps must increase");
                previousCap = bracket.notionalCapUnits();
            }
            CoreGuards.rejectIf(
                    previousCap < maxPositionNotionalUnits,
                    "risk limit brackets must cover max position notional");
        }

        public CoreInstrumentRiskLimits forProduct(ProductLine productLine) {
            java.util.Objects.requireNonNull(productLine, "productLine");
            CoreGuards.rejectIf(!productLine.isDerivative(), "spot has no derivative risk limits");
            boolean option = productLine.isOptionProduct();
            CoreGuards.rejectIf(
                    !option && maxLeveragePpm < 1_000_000L, "futures leverage must be at least 1x");
            boolean canonical = !option || maxLeveragePpm == 0;
            for (CoreRiskLimitBracket bracket : riskLimitBrackets) {
                if (option) {
                    CoreGuards.rejectIf(
                            bracket.optionMarginFactorPpm() <= 0
                                    || bracket.optionMarginFactorPpm() > 10_000_000L,
                            "invalid option margin factor");
                    canonical &= bracket.maxLeveragePpm() == 0;
                } else {
                    CoreGuards.rejectIf(
                            bracket.maxLeveragePpm() < 1_000_000L
                                    || bracket.maxLeveragePpm() > maxLeveragePpm,
                            "risk bracket leverage exceeds futures limits");
                    canonical &= bracket.optionMarginFactorPpm() == 0;
                }
            }
            if (canonical) return this;
            return new CoreInstrumentRiskLimits(
                    initialMarginRatePpm,
                    option ? 0 : maxLeveragePpm,
                    maxPositionNotionalUnits,
                    userOpenInterestLimitRatePpm,
                    userOpenInterestLimitFloorUnits,
                    riskLimitBrackets.stream()
                            .map(bracket ->
                                    new CoreRiskLimitBracket(
                                            bracket.notionalCapUnits(),
                                            option ? 0 : bracket.maxLeveragePpm(),
                                            bracket.initialMarginRatePpm(),
                                            bracket.maintenanceMarginRatePpm(),
                                            option ? bracket.optionMarginFactorPpm() : 0))
                            .toList());
        }
    }

    public record CoreLeverageView(
            String instrumentId, CoreMarginMode marginMode, long leveragePpm) {
        public CoreLeverageView {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(instrumentId)
                            || marginMode == null
                            || leveragePpm < 1_000_000L,
                    "invalid leverage view");
        }
    }

    public record CoreLiquidationActionView(
            long liquidationId,
            long userId,
            String instrumentId,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            long triggerPriceSequence,
            long signedQuantitySteps,
            long closeQuantitySteps,
            long markPriceTicks,
            String status,
            long cursorOrderId) {
        public CoreLiquidationActionView(
                long liquidationId,
                long userId,
                String instrumentId,
                CoreMarginMode marginMode,
                CorePositionSide positionSide,
                long triggerPriceSequence,
                long signedQuantitySteps,
                long closeQuantitySteps,
                long markPriceTicks) {
            this(
                    liquidationId,
                    userId,
                    instrumentId,
                    marginMode,
                    positionSide,
                    triggerPriceSequence,
                    signedQuantitySteps,
                    closeQuantitySteps,
                    markPriceTicks,
                    "PLANNED",
                    0);
        }

        public CoreLiquidationActionView {
            if (liquidationId <= 0
                    || userId <= 0
                    || CoreGuards.isBlank(instrumentId)
                    || marginMode == null
                    || positionSide == null
                    || triggerPriceSequence <= 0
                    || signedQuantitySteps == 0
                    || closeQuantitySteps <= 0
                    || closeQuantitySteps > Math.absExact(signedQuantitySteps)
                    || markPriceTicks <= 0
                    || CoreGuards.isBlank(status)
                    || cursorOrderId < 0) {
                throw new IllegalArgumentException("invalid Core liquidation action");
            }
        }
    }

    public record CoreLiquidationBatchResultView(
            int offeredActions,
            int appliedActions,
            int pendingActions,
            int obsoleteActions,
            int processedOrders,
            int riskScanContinuedUsers) {
        public CoreLiquidationBatchResultView {
            if (offeredActions < 0
                    || offeredActions > ExecuteLiquidationBatchCommand.MAX_ACTIONS
                    || appliedActions < 0
                    || pendingActions < 0
                    || obsoleteActions < 0
                    || (long) appliedActions + pendingActions + obsoleteActions != offeredActions
                    || processedOrders < 0
                    || processedOrders > ExecuteLiquidationBatchCommand.MAX_CANCEL_ORDERS
                    || riskScanContinuedUsers < 0
                    || riskScanContinuedUsers
                            > ExecuteLiquidationBatchCommand.MAX_RISK_SCAN_USERS) {
                throw new IllegalArgumentException("invalid liquidation batch result");
            }
        }
    }

    public record CoreLiquidationProgressView(
            boolean complete, long nextCursorOrderId, int processedOrders) {
        public CoreLiquidationProgressView {
            CoreGuards.rejectIf(
                    nextCursorOrderId < 0
                            || processedOrders < 0
                            || processedOrders > 1024
                            || (complete && nextCursorOrderId != 0),
                    "invalid liquidation progress");
        }
    }

    public record CoreLiquidationWorkView(
            ProductLine productLine,
            long nextCursorLiquidationId,
            boolean complete,
            CoreRiskScanContinuation riskScanContinuation,
            List<CoreLiquidationActionView> actions,
            List<Resolution> resolutions) {
        public CoreLiquidationWorkView {
            CoreGuards.rejectIf(
                    productLine == null
                            || nextCursorLiquidationId < 0
                            || actions == null
                            || resolutions == null,
                    "invalid Core liquidation work");
            actions = List.copyOf(actions);
            resolutions = List.copyOf(resolutions);
            CoreGuards.rejectIf(
                    !actions.isEmpty() && !resolutions.isEmpty(),
                    "Core work page must contain one purpose");
        }

        public boolean riskScanPending() {
            return riskScanContinuation != null;
        }

        public enum Purpose {
            EXECUTION,
            INSURANCE,
            ADL
        }

        public record Query(
                ProductLine productLine,
                Purpose purpose,
                long afterLiquidationId,
                int maxItems,
                int maxBytes) {
            public Query {
                CoreGuards.rejectIf(
                        productLine == null
                                || purpose == null
                                || afterLiquidationId < 0
                                || maxItems < 1
                                || maxItems > 1_000
                                || maxBytes < 256
                                || maxBytes > 1_048_576,
                        "invalid Core liquidation work query");
            }
        }

        public record Resolution(
                long liquidationId,
                long userId,
                String instrumentId,
                String asset,
                CoreMarginMode marginMode,
                CorePositionSide positionSide,
                long triggerPriceSequence,
                long signedQuantitySteps,
                long deficitUnits,
                long recommendedCoveredUnits,
                Purpose purpose) {
            public Resolution {
                if (liquidationId <= 0
                        || userId <= 0
                        || CoreGuards.isBlank(instrumentId)
                        || CoreGuards.isBlank(asset)
                        || marginMode == null
                        || positionSide == null
                        || triggerPriceSequence <= 0
                        || signedQuantitySteps == 0
                        || deficitUnits <= 0
                        || recommendedCoveredUnits < 0
                        || recommendedCoveredUnits > deficitUnits
                        || purpose == null
                        || purpose == Purpose.EXECUTION
                        || purpose == Purpose.ADL && recommendedCoveredUnits != 0) {
                    throw new IllegalArgumentException("invalid Core liquidation resolution work");
                }
            }
        }
    }

    public enum CoreMarginMode {
        CROSS(0),
        ISOLATED(1);
        private final int wireCode;

        CoreMarginMode(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public static CoreMarginMode fromWireCode(int wireCode) {
            return switch (wireCode) {
                case 0 -> CROSS;
                case 1 -> ISOLATED;
                default -> throw new ProtocolException("unsupported margin mode: " + wireCode);
            };
        }
    }

    public record CoreOpenInterestView(
            String instrumentId, long longQuantitySteps, long shortQuantitySteps) {
        public CoreOpenInterestView {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(instrumentId)
                            || longQuantitySteps < 0
                            || shortQuantitySteps < 0,
                    "invalid core open interest view");
            instrumentId = instrumentId.trim().toUpperCase(java.util.Locale.ROOT);
        }
    }

    public record CoreOpenOrdersQuery(String instrumentId, long beforeOrderId, int limit) {
        public CoreOpenOrdersQuery {
            instrumentId =
                    instrumentId == null
                            ? ""
                            : instrumentId.trim().toUpperCase(java.util.Locale.ROOT);
            CoreGuards.rejectIf(
                    beforeOrderId < 0 || limit < 1 || limit > 1_001, "invalid open orders query");
        }
    }

    public record CoreOpenOrdersView(List<CoreOrderStateView> orders) {
        public CoreOpenOrdersView {
            orders = List.copyOf(orders);
        }
    }

    public record CoreOrderBatchResult(List<CoreOrderBatchResult.Item> items) {
        public static final int MAX_ITEMS = 50;

        public CoreOrderBatchResult {
            CoreGuards.rejectIf(
                    items == null || items.isEmpty() || items.size() > MAX_ITEMS,
                    "invalid order batch result");
            items = List.copyOf(items);
            for (int index = 0; index < items.size(); index++) {
                Item item = items.get(index);
                CoreGuards.rejectIf(
                        item == null || item.index() != index,
                        "order batch result indexes must be contiguous");
            }
        }

        public List<Item> results() {
            return items;
        }

        public record Item(
                int index,
                long orderId,
                long originalOrderId,
                long replacementOrderId,
                ResponseStatus status,
                CoreResultCode resultCode,
                CoreOrderStateView order,
                List<CoreExecutionView> executions) {
            public Item {
                CoreGuards.rejectIf(
                        index < 0
                                || orderId <= 0
                                || originalOrderId < 0
                                || replacementOrderId < 0
                                || status == null
                                || resultCode == null,
                        "invalid order batch result item");
                executions = executions == null ? List.of() : List.copyOf(executions);
            }
        }
    }

    public record CoreOrderBookBootstrapPage(
            String snapshotId,
            long exportSequence,
            String nextSymbolCursor,
            boolean complete,
            List<CoreBookLevelView> levels) {
        public CoreOrderBookBootstrapPage {
            snapshotId = snapshotId == null ? "" : snapshotId.trim();
            nextSymbolCursor = nextSymbolCursor == null ? "" : nextSymbolCursor.trim();
            CoreGuards.rejectIf(
                    snapshotId.isEmpty()
                            || exportSequence < 0
                            || levels == null
                            || complete && !nextSymbolCursor.isEmpty()
                            || !complete && nextSymbolCursor.isEmpty(),
                    "invalid order-book bootstrap page");
            CoreGuards.rejectIf(snapshotId.length() != 36, "invalid bootstrap snapshot id");
            try {
                java.util.UUID.fromString(snapshotId);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("invalid bootstrap snapshot id", exception);
            }
            levels = List.copyOf(levels);
        }
    }

    public record CoreOrderBookBootstrapQuery(
            String snapshotId, String symbolCursor, int limit, int depth) {
        public static final int DEFAULT_LIMIT = 20;
        public static final int MAX_LIMIT = 50;

        public CoreOrderBookBootstrapQuery {
            snapshotId = snapshotId == null ? "" : snapshotId.trim();
            symbolCursor = symbolCursor == null ? "" : symbolCursor.trim().toUpperCase(Locale.ROOT);
            if (!snapshotId.isEmpty()) {
                CoreGuards.rejectIf(snapshotId.length() != 36, "invalid bootstrap snapshot id");
                try {
                    java.util.UUID.fromString(snapshotId);
                } catch (IllegalArgumentException exception) {
                    throw new IllegalArgumentException("invalid bootstrap snapshot id", exception);
                }
            }
            CoreGuards.rejectIf(
                    !symbolCursor.isEmpty() && !CoreOrderBookQuery.validSymbol(symbolCursor),
                    "invalid bootstrap instrumentId cursor");
            CoreGuards.rejectIf(
                    snapshotId.isEmpty() && !symbolCursor.isEmpty(),
                    "bootstrap cursor requires snapshot id");
            if (limit == 0) limit = DEFAULT_LIMIT;
            CoreGuards.rejectIf(
                    limit < 1 || limit > MAX_LIMIT, "invalid bootstrap instrumentId limit");
            if (depth == 0) depth = CoreOrderBookQuery.DEFAULT_DEPTH;
            CoreGuards.rejectIf(
                    depth < 1 || depth > CoreOrderBookQuery.MAX_DEPTH,
                    "invalid bootstrap book depth");
        }
    }

    public record CoreOrderBookQuery(String instrumentId, int depth) {
        public static final int DEFAULT_DEPTH = 30;
        public static final int MAX_DEPTH = 100;

        public CoreOrderBookQuery {
            com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
            if (depth == 0) depth = DEFAULT_DEPTH;
            CoreGuards.rejectIf(depth < 1 || depth > MAX_DEPTH, "invalid book depth");
        }

        static boolean validSymbol(String value) {
            return com.surprising.product.api.utils.InstrumentIds.valid(value);
        }
    }

    public record CoreOrderBookView(long exportSequence, List<CoreBookLevelView> levels) {
        public CoreOrderBookView {
            CoreGuards.rejectIf(
                    exportSequence < 0 || levels == null,
                    "invalid Core order-book projection view");
            levels = List.copyOf(levels);
        }
    }

    public record CoreOrderPreflightView(String reservationAsset, long reservedUnits) {
        public CoreOrderPreflightView {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(reservationAsset) || reservedUnits <= 0,
                    "invalid order preflight result");
        }
    }

    /** 后台订单价格保护规则；随合约注册写入 Core 日志及快照。 */
    public record CoreOrderProtection(
            long marketMaxSlippagePpm,
            long marketMaxMarkAgeMs,
            boolean limitPriceProtectionEnabled,
            long limitPriceBandPpm,
            long limitPriceMaxMarkAgeMs) {
        public CoreOrderProtection {
            if (marketMaxSlippagePpm < 0
                    || marketMaxSlippagePpm >= 1_000_000
                    || limitPriceBandPpm < 0
                    || limitPriceBandPpm >= 1_000_000
                    || marketMaxMarkAgeMs < 1
                    || marketMaxMarkAgeMs > 600_000
                    || limitPriceMaxMarkAgeMs < 1
                    || limitPriceMaxMarkAgeMs > 600_000)
                throw new IllegalArgumentException("invalid order price protection");
        }

        public static CoreOrderProtection initial() {
            return new CoreOrderProtection(10_000, 5_000, false, 50_000, 5_000);
        }
    }

    public enum CoreOrderSide {
        BUY(1),
        SELL(2);
        private final int wireCode;

        CoreOrderSide(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public static CoreOrderSide fromWireCode(int wireCode) {
            return switch (wireCode) {
                case 1 -> BUY;
                case 2 -> SELL;
                default -> throw new ProtocolException("unsupported order side: " + wireCode);
            };
        }
    }

    public enum CoreOrderType {
        LIMIT(1),
        MARKET(2);
        private final int wireCode;

        CoreOrderType(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public static CoreOrderType fromWireCode(int wireCode) {
            return switch (wireCode) {
                case 1 -> LIMIT;
                case 2 -> MARKET;
                default -> throw new ProtocolException("unsupported order type: " + wireCode);
            };
        }
    }

    public enum CorePositionMode {
        ONE_WAY(0),
        HEDGE(1);
        private final int wireCode;

        CorePositionMode(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public static CorePositionMode fromWireCode(int wireCode) {
            return Arrays.stream(values())
                    .filter(value -> value.wireCode == wireCode)
                    .findFirst()
                    .orElseThrow(
                            () -> new ProtocolException("unsupported position mode: " + wireCode));
        }
    }

    public enum CorePositionSide {
        NET(0),
        LONG(1),
        SHORT(2);
        private final int wireCode;

        CorePositionSide(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public boolean hedgeSide() {
            return this != NET;
        }

        public static CorePositionSide fromWireCode(int wireCode) {
            return switch (wireCode) {
                case 0 -> NET;
                case 1 -> LONG;
                case 2 -> SHORT;
                default -> throw new ProtocolException("unsupported position side: " + wireCode);
            };
        }
    }

    public record CorePositionView(
            String instrumentId,
            String marginAsset,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            long signedQuantitySteps,
            long entryPriceTicks,
            long entryValueTicks,
            long realizedPnlUnits,
            long positionMarginUnits) {
        public CorePositionView(
                String instrumentId,
                String marginAsset,
                long signedQuantitySteps,
                long entryPriceTicks,
                long entryValueTicks,
                long realizedPnlUnits,
                long positionMarginUnits) {
            this(
                    instrumentId,
                    marginAsset,
                    CoreMarginMode.CROSS,
                    CorePositionSide.NET,
                    signedQuantitySteps,
                    entryPriceTicks,
                    entryValueTicks,
                    realizedPnlUnits,
                    positionMarginUnits);
        }
    }

    public record CoreReservationView(
            long orderId,
            String instrumentId,
            ReservationKind kind,
            String asset,
            long reservedUnits,
            long releasedUnits,
            long consumedUnits,
            long orderQuantitySteps) {}

    /** 有序风险档的金额上界及金融参数；编号和下界由所在列表的位置与前档上界确定。 */
    public record CoreRiskLimitBracket(
            long notionalCapUnits,
            long maxLeveragePpm,
            long initialMarginRatePpm,
            long maintenanceMarginRatePpm,
            long optionMarginFactorPpm) {
        public CoreRiskLimitBracket {
            CoreGuards.rejectIf(
                    notionalCapUnits <= 0
                            || initialMarginRatePpm <= 0
                            || initialMarginRatePpm > 1_000_000L
                            || maintenanceMarginRatePpm <= 0
                            || maintenanceMarginRatePpm > 1_000_000L,
                    "invalid risk limit bracket");
        }

        public CoreRiskLimitBracket(
                long notionalCapUnits,
                long maxLeveragePpm,
                long initialMarginRatePpm,
                long maintenanceMarginRatePpm) {
            this(
                    notionalCapUnits,
                    maxLeveragePpm,
                    initialMarginRatePpm,
                    maintenanceMarginRatePpm,
                    1_000_000L);
        }
    }

    public record CoreRiskScanContinuation(
            String instrumentId, long priceSequence, long lastUserId) {
        private static final int MAX_SYMBOL_BYTES = 64;

        public CoreRiskScanContinuation {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(instrumentId)
                            || instrumentId.getBytes(StandardCharsets.UTF_8).length
                                    > MAX_SYMBOL_BYTES
                            || priceSequence < 0
                            || lastUserId < 0,
                    "invalid risk scan continuation");
        }

        public boolean exact() {
            return priceSequence > 0 && !"-".equals(instrumentId);
        }
    }

    public record CoreRiskScanControlView(
            long version,
            String ruleName,
            boolean enabled,
            long scanDelayMs,
            int scanBatchSize,
            String updatedBy,
            String reason,
            long updatedAtEpochMillis) {
        public CoreRiskScanControlView {
            if (version <= 0
                    || CoreGuards.isBlank(ruleName)
                    || ruleName.length() > 128
                    || scanDelayMs < 0
                    || scanBatchSize < 1
                    || scanBatchSize > ExecuteLiquidationBatchCommand.MAX_RISK_SCAN_USERS
                    || CoreGuards.isBlank(updatedBy)
                    || updatedBy.length() > 128
                    || CoreGuards.isBlank(reason)
                    || reason.length() > 500
                    || updatedAtEpochMillis < 0) {
                throw new IllegalArgumentException("invalid risk scan control view");
            }
            ruleName = ruleName.trim();
            updatedBy = updatedBy.trim();
            reason = reason.trim();
        }
    }

    public record CoreRiskSnapshotView(
            long userId,
            String instrumentId,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            String settleAsset,
            long signedQuantitySteps,
            long entryPriceTicks,
            long markPriceTicks,
            long notionalUnits,
            long positionMarginUnits,
            long priceSequence,
            long walletBalanceUnits,
            long equityUnits,
            long unrealizedPnlUnits,
            long maintenanceMarginUnits,
            long marginRatioPpm,
            String status) {}

    public record CoreSettlementProgressView(
            long settlementId,
            boolean complete,
            boolean ordersComplete,
            long nextCursorOrderId,
            long nextCursorUserId,
            int processedOrders,
            int processedUsers,
            long requiredInsuranceUnits) {
        public CoreSettlementProgressView(
                long settlementId,
                boolean complete,
                boolean ordersComplete,
                long nextCursorOrderId,
                long nextCursorUserId,
                int processedOrders,
                int processedUsers) {
            this(
                    settlementId,
                    complete,
                    ordersComplete,
                    nextCursorOrderId,
                    nextCursorUserId,
                    processedOrders,
                    processedUsers,
                    0);
        }

        public CoreSettlementProgressView(
                long settlementId, boolean complete, long nextCursorUserId, int processedUsers) {
            this(settlementId, complete, true, 0, nextCursorUserId, 0, processedUsers);
        }

        public CoreSettlementProgressView {
            if (settlementId < 0
                    || nextCursorOrderId < 0
                    || nextCursorUserId < 0
                    || requiredInsuranceUnits < 0
                    || requiredInsuranceUnits > 0
                            && (complete || !ordersComplete || processedUsers != 0)
                    || processedOrders < 0
                    || processedOrders > 1024
                    || processedUsers < 0
                    || processedUsers > 4096
                    || (ordersComplete && nextCursorOrderId != 0)
                    || (!ordersComplete && nextCursorUserId != 0)
                    || (complete && (nextCursorOrderId != 0 || nextCursorUserId != 0))) {
                throw new IllegalArgumentException("invalid settlement progress");
            }
        }
    }

    public enum CoreTimeInForce {
        GTC(1),
        IOC(2),
        FOK(3),
        GTX(4);
        private final int wireCode;

        CoreTimeInForce(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public boolean immediate() {
            return this == IOC || this == FOK;
        }

        public static CoreTimeInForce fromWireCode(int wireCode) {
            return switch (wireCode) {
                case 1 -> GTC;
                case 2 -> IOC;
                case 3 -> FOK;
                case 4 -> GTX;
                default -> throw new ProtocolException("unsupported time in force: " + wireCode);
            };
        }
    }

    /** Read-only committed replay observation; no command/wire/snapshot changes. */
    public record CoreTradeFeeObservation(
            long orderId,
            long userId,
            String instrumentId,
            String asset,
            long cumulativeFeeUnits,
            long clusterPosition,
            long occurredAt) {}

    public record CoreTreasuryAssetView(
            String asset,
            long feeBalanceUnits,
            long insuranceBalanceUnits,
            long insuranceDeficitUnits,
            long liquidationFeeBalanceUnits,
            long fundingResidualBalanceUnits,
            long roundingResidualBalanceUnits,
            long clearingPnlBalanceUnits) {
        public CoreTreasuryAssetView(
                String asset,
                long feeBalanceUnits,
                long insuranceBalanceUnits,
                long insuranceDeficitUnits) {
            this(asset, feeBalanceUnits, insuranceBalanceUnits, insuranceDeficitUnits, 0, 0, 0, 0);
        }

        public CoreTreasuryAssetView {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(asset)
                            || insuranceBalanceUnits < 0
                            || insuranceDeficitUnits < 0,
                    "invalid core treasury asset view");
        }
    }

    public enum CoreTriggerCondition {
        GREATER_OR_EQUAL,
        LESS_OR_EQUAL
    }

    public record CoreTriggerOrderQuery(
            long triggerOrderId,
            String instrumentId,
            long beforeTriggerOrderId,
            int limit,
            CoreTriggerOrderStatus status,
            long expiresBeforeEpochMillis) {
        public CoreTriggerOrderQuery(
                long triggerOrderId, String instrumentId, long beforeTriggerOrderId, int limit) {
            this(triggerOrderId, instrumentId, beforeTriggerOrderId, limit, null, 0);
        }

        public CoreTriggerOrderQuery(
                long triggerOrderId,
                String instrumentId,
                long beforeTriggerOrderId,
                int limit,
                CoreTriggerOrderStatus status) {
            this(triggerOrderId, instrumentId, beforeTriggerOrderId, limit, status, 0);
        }

        public CoreTriggerOrderQuery {
            instrumentId =
                    instrumentId == null
                            ? ""
                            : instrumentId.trim().toUpperCase(java.util.Locale.ROOT);
            CoreGuards.rejectIf(
                    triggerOrderId < 0
                            || beforeTriggerOrderId < 0
                            || limit < 1
                            || limit > 1001
                            || expiresBeforeEpochMillis < 0,
                    "invalid trigger order query");
        }
    }

    public enum CoreTriggerOrderStatus {
        PENDING,
        TRIGGERING,
        TRIGGERED,
        TRIGGER_FAILED,
        CANCELED,
        EXPIRED;

        public boolean open() {
            return this == PENDING || this == TRIGGERING;
        }
    }

    public enum CoreTriggerOrderType {
        TAKE_PROFIT,
        STOP_LOSS,
        TRAILING_STOP
    }

    /** Price stream used to evaluate a conditional order. */
    public enum CoreTriggerPriceSource {
        MARK,
        LAST,
        INDEX
    }

    public record CoreUserStateView(
            ProductLine productLine,
            long userId,
            long revision,
            CorePositionMode positionMode,
            List<CoreBalanceView> balances,
            List<CoreReservationView> reservations,
            List<CorePositionView> positions,
            List<CoreLeverageView> leverages) {
        public CoreUserStateView {
            CoreGuards.rejectIf(
                    productLine == null
                            || userId <= 0
                            || revision < 0
                            || positionMode == null
                            || balances == null
                            || reservations == null
                            || positions == null
                            || leverages == null,
                    "invalid core user state view");
            balances = List.copyOf(balances);
            reservations = List.copyOf(reservations);
            positions = List.copyOf(positions);
            leverages = List.copyOf(leverages);
        }

        public CoreUserStateView(
                ProductLine productLine,
                long userId,
                long revision,
                List<CoreBalanceView> balances,
                List<CoreReservationView> reservations,
                List<CorePositionView> positions) {
            this(
                    productLine,
                    userId,
                    revision,
                    CorePositionMode.ONE_WAY,
                    balances,
                    reservations,
                    positions,
                    List.of());
        }

        public CoreUserStateView(
                ProductLine productLine,
                long userId,
                long revision,
                CorePositionMode positionMode,
                List<CoreBalanceView> balances,
                List<CoreReservationView> reservations,
                List<CorePositionView> positions) {
            this(
                    productLine,
                    userId,
                    revision,
                    positionMode,
                    balances,
                    reservations,
                    positions,
                    List.of());
        }
    }

    public record ExecuteAdlCommand(
            long liquidationId,
            long targetUserId,
            String instrumentId,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            long expectedSignedQuantitySteps,
            long expectedEntryPriceTicks,
            long markPriceSequence,
            long closeQuantitySteps,
            long coveredUnits) {
        public ExecuteAdlCommand {
            if (liquidationId <= 0
                    || targetUserId <= 0
                    || CoreGuards.isBlank(instrumentId)
                    || marginMode == null
                    || positionSide == null
                    || expectedSignedQuantitySteps == 0
                    || expectedEntryPriceTicks <= 0
                    || markPriceSequence <= 0
                    || closeQuantitySteps <= 0
                    || closeQuantitySteps > Math.absExact(expectedSignedQuantitySteps)
                    || coveredUnits <= 0) {
                throw new IllegalArgumentException("invalid ADL command");
            }
            instrumentId = instrumentId.trim().toUpperCase();
        }
    }

    public record ExecuteLiquidationBatchAction(
            long liquidationId,
            long userId,
            String instrumentId,
            long triggerPriceSequence,
            long executionPriceTicks,
            long cursorOrderId) {
        private static final int MAX_SYMBOL_BYTES = 64;

        public ExecuteLiquidationBatchAction {
            if (liquidationId <= 0
                    || userId <= 0
                    || CoreGuards.isBlank(instrumentId)
                    || instrumentId.getBytes(StandardCharsets.UTF_8).length > MAX_SYMBOL_BYTES
                    || triggerPriceSequence <= 0
                    || executionPriceTicks <= 0
                    || cursorOrderId < 0) {
                throw new IllegalArgumentException("invalid liquidation batch action");
            }
        }
    }

    public record ExecuteLiquidationBatchCommand(
            List<ExecuteLiquidationBatchAction> actions,
            int maxCancelOrders,
            long liquidationFeeRatePpm,
            CoreRiskScanContinuation riskScanContinuation,
            int maxRiskScanUsers) {
        public static final int WIRE_VERSION = 1;
        public static final int MAX_ACTIONS = 1_000;
        public static final int MAX_CANCEL_ORDERS = 1_024;
        public static final int MAX_RISK_SCAN_USERS = 4_096;

        public static ExecuteLiquidationBatchCommand fromWork(
                CoreLiquidationWorkView work, long liquidationFeeRatePpm, int maxRiskScanUsers) {
            CoreGuards.rejectIf(work == null, "liquidation work is required");
            List<ExecuteLiquidationBatchAction> actions =
                    work.actions().stream()
                            .map(action ->
                                    new ExecuteLiquidationBatchAction(
                                            action.liquidationId(),
                                            action.userId(),
                                            action.instrumentId(),
                                            action.triggerPriceSequence(),
                                            action.markPriceTicks(),
                                            action.cursorOrderId()))
                            .toList();
            boolean continueScan = work.riskScanPending() && maxRiskScanUsers > 0;
            return new ExecuteLiquidationBatchCommand(
                    actions,
                    MAX_CANCEL_ORDERS,
                    liquidationFeeRatePpm,
                    continueScan ? work.riskScanContinuation() : null,
                    continueScan ? maxRiskScanUsers : 0);
        }

        public ExecuteLiquidationBatchCommand {
            if (actions == null
                    || actions.size() > MAX_ACTIONS
                    || maxCancelOrders < 1
                    || maxCancelOrders > MAX_CANCEL_ORDERS
                    || liquidationFeeRatePpm < 0
                    || liquidationFeeRatePpm > 1_000_000
                    || riskScanContinuation == null && maxRiskScanUsers != 0
                    || riskScanContinuation != null
                            && (!riskScanContinuation.exact()
                                    || maxRiskScanUsers < 1
                                    || maxRiskScanUsers > MAX_RISK_SCAN_USERS)
                    || actions.isEmpty() && riskScanContinuation == null) {
                throw new IllegalArgumentException("invalid liquidation batch command");
            }
            actions = List.copyOf(actions);
            long previousLiquidationId = 0;
            for (ExecuteLiquidationBatchAction action : actions) {
                CoreGuards.rejectIf(
                        action == null || action.liquidationId() <= previousLiquidationId,
                        "liquidation batch actions must be sorted and unique");
                previousLiquidationId = action.liquidationId();
            }
        }
    }

    public record ExecuteLiquidationCommand(
            long liquidationId,
            long triggerPriceSequence,
            long executionPriceTicks,
            long liquidationFeeRatePpm,
            long cursorOrderId,
            int maxOrders) {
        public static final int DEFAULT_MAX_ORDERS = 1_024;

        public ExecuteLiquidationCommand(
                long liquidationId,
                long triggerPriceSequence,
                long executionPriceTicks,
                long liquidationFeeRatePpm) {
            this(
                    liquidationId,
                    triggerPriceSequence,
                    executionPriceTicks,
                    liquidationFeeRatePpm,
                    0,
                    DEFAULT_MAX_ORDERS);
        }

        public ExecuteLiquidationCommand {
            CoreGuards.rejectIf(
                    liquidationId <= 0
                            || triggerPriceSequence < 0
                            || executionPriceTicks <= 0
                            || liquidationFeeRatePpm < 0
                            || liquidationFeeRatePpm > 1_000_000
                            || cursorOrderId < 0
                            || maxOrders < 1
                            || maxOrders > DEFAULT_MAX_ORDERS,
                    "invalid liquidation execution command");
        }
    }

    /** 创建触发单的条件与执行意图。归属、生命周期、时间和费率由 Core 确定。 */
    public record PlaceTriggerOrderCommand(
            long triggerOrderId,
            String clientTriggerOrderId,
            String ocoGroupId,
            String instrumentId,
            CoreOrderSide side,
            CoreTriggerOrderType triggerType,
            CoreTriggerCondition triggerCondition,
            long triggerPriceTicks,
            long activationPriceTicks,
            long callbackRatePpm,
            CoreOrderType orderType,
            CoreTimeInForce timeInForce,
            long priceTicks,
            long quantitySteps,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            long expiresAtEpochMillis,
            CoreTriggerPriceSource priceSource) {
        public PlaceTriggerOrderCommand {
            clientTriggerOrderId = Objects.requireNonNullElse(clientTriggerOrderId, "");
            ocoGroupId = Objects.requireNonNullElse(ocoGroupId, "");
            if (triggerOrderId <= 0
                    || CoreGuards.isBlank(instrumentId)
                    || side == null
                    || triggerType == null
                    || triggerCondition == null
                    || triggerPriceTicks < 0
                    || activationPriceTicks < 0
                    || callbackRatePpm < 0
                    || orderType == null
                    || timeInForce == null
                    || priceTicks < 0
                    || quantitySteps <= 0
                    || marginMode == null
                    || positionSide == null
                    || expiresAtEpochMillis < 0
                    || priceSource == null) {
                throw new IllegalArgumentException("invalid trigger placement");
            }
        }

        public CoreTriggerOrderStateView materialize(
                ProductLine productLine, long userId, long clusterTimestamp) {
            CoreGuards.rejectIf(clusterTimestamp <= 0, "clusterTimestamp must be positive");
            return new CoreTriggerOrderStateView(
                    triggerOrderId,
                    productLine,
                    userId,
                    clientTriggerOrderId,
                    ocoGroupId,
                    instrumentId,
                    side,
                    triggerType,
                    triggerCondition,
                    triggerPriceTicks,
                    activationPriceTicks,
                    callbackRatePpm,
                    0,
                    0,
                    0,
                    orderType,
                    timeInForce,
                    priceTicks,
                    quantitySteps,
                    marginMode,
                    positionSide,
                    CoreTriggerOrderStatus.PENDING,
                    0,
                    0,
                    0,
                    "",
                    expiresAtEpochMillis,
                    0,
                    clusterTimestamp,
                    clusterTimestamp,
                    1,
                    priceSource);
        }
    }

    /**
     * Internal realtime envelope. Sequence is a committed cluster log position, not an entity
     * revision.
     */
    public record RealtimeFrame(
            ProductLine productLine,
            Kind kind,
            long userId,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String instrumentId,
            String entityId,
            byte[] payload) {
        public enum Kind {
            USER,
            ORDER,
            TRIGGER,
            TRADE,
            BOOK,
            INDEX,
            MARK,
            FUNDING,
            CANDLE,
            SNAPSHOT_BEGIN,
            SNAPSHOT_END,
            SNAPSHOT_UNAVAILABLE,
            BALANCE,
            POSITION,
            METADATA,
            RESERVATION,
            LEVERAGE,
            SNAPSHOT_REQUEST,
            COMMIT_BEGIN,
            COMMIT_END,
            BOOK_REQUEST,
            EXECUTION,
            RISK
        }

        public RealtimeFrame {
            CoreGuards.rejectIf(
                    productLine == null
                            || kind == null
                            || userId < 0
                            || sequence < 0
                            || ordinal < 0
                            || timestamp < 0
                            || snapshotId < 0
                            || instrumentId == null
                            || entityId == null
                            || payload == null,
                    "invalid realtime frame");
            payload = payload.clone();
        }

        public int payloadLength() {
            return payload.length;
        }

        byte[] payloadUnsafe() {
            return payload;
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof RealtimeFrame that
                    && productLine == that.productLine
                    && kind == that.kind
                    && userId == that.userId
                    && sequence == that.sequence
                    && ordinal == that.ordinal
                    && timestamp == that.timestamp
                    && snapshotId == that.snapshotId
                    && java.util.Objects.equals(instrumentId, that.instrumentId)
                    && java.util.Objects.equals(entityId, that.entityId)
                    && java.util.Arrays.equals(payload, that.payload);
        }

        @Override
        public int hashCode() {
            int result =
                    java.util.Objects.hash(
                            productLine,
                            kind,
                            userId,
                            sequence,
                            ordinal,
                            timestamp,
                            snapshotId,
                            instrumentId,
                            entityId);
            return 31 * result + java.util.Arrays.hashCode(payload);
        }
    }

    public enum ReservationKind {
        SPOT_ASSET(1),
        DERIVATIVE_MARGIN(2);
        private final int wireCode;

        ReservationKind(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public static ReservationKind fromWireCode(int wireCode) {
            return Arrays.stream(values())
                    .filter(value -> value.wireCode == wireCode)
                    .findFirst()
                    .orElseThrow(() ->
                            new ProtocolException("unsupported reservation kind: " + wireCode));
        }
    }

    public record ResolveLiquidationCommand(
            long liquidationId, Resolution resolution, long coveredUnits) {
        public ResolveLiquidationCommand {
            CoreGuards.rejectIf(
                    liquidationId <= 0 || resolution == null || coveredUnits < 0,
                    "invalid liquidation resolution command");
        }

        public enum Resolution {
            INSURANCE,
            ADL,
            COMPLETED
        }
    }

    public enum ResponseStatus {
        APPLIED(1),
        DUPLICATE(2),
        OK(3),
        REJECTED(4);
        private static final ResponseStatus[] BY_WIRE_CODE;

        static {
            ResponseStatus[] constants = values();
            int max = 0;
            for (ResponseStatus value : constants) max = Math.max(max, value.wireCode);
            BY_WIRE_CODE = new ResponseStatus[max + 1];
            for (ResponseStatus value : constants) {
                if (value.wireCode < 0 || BY_WIRE_CODE[value.wireCode] != null) {
                    throw new ExceptionInInitializerError("duplicate or negative wire code");
                }
                BY_WIRE_CODE[value.wireCode] = value;
            }
        }

        private final int wireCode;

        ResponseStatus(int wireCode) {
            this.wireCode = wireCode;
        }

        public int wireCode() {
            return wireCode;
        }

        public static ResponseStatus fromWireCode(int wireCode) {
            if (wireCode >= 0 && wireCode < BY_WIRE_CODE.length) {
                ResponseStatus value = BY_WIRE_CODE[wireCode];
                if (value != null) return value;
            }
            throw new ProtocolException("unsupported response status: " + wireCode);
        }
    }

    public record SettleInstrumentCommand(
            long settlementId,
            String instrumentId,
            long settlementPriceTicks,
            long cursorUserId,
            int maxUsers,
            long cursorOrderId,
            int maxOrders) {
        public static final int DEFAULT_MAX_USERS = 256;
        public static final int DEFAULT_MAX_ORDERS = 1_024;

        public SettleInstrumentCommand(
                long settlementId, String instrumentId, long settlementPriceTicks) {
            this(
                    settlementId,
                    instrumentId,
                    settlementPriceTicks,
                    0,
                    DEFAULT_MAX_USERS,
                    0,
                    DEFAULT_MAX_ORDERS);
        }

        public SettleInstrumentCommand(
                long settlementId,
                String instrumentId,
                long settlementPriceTicks,
                long cursorUserId,
                int maxUsers) {
            this(
                    settlementId,
                    instrumentId,
                    settlementPriceTicks,
                    cursorUserId,
                    maxUsers,
                    0,
                    DEFAULT_MAX_ORDERS);
        }

        public SettleInstrumentCommand {
            if (settlementId <= 0
                    || CoreGuards.isBlank(instrumentId)
                    || settlementPriceTicks < 0
                    || cursorUserId < 0
                    || maxUsers < 1
                    || maxUsers > 4096
                    || cursorOrderId < 0
                    || maxOrders < 1
                    || maxOrders > DEFAULT_MAX_ORDERS) {
                throw new IllegalArgumentException("invalid instrument settlement command");
            }
        }
    }

    public record TransferFundsCommand(
            long transferId,
            ProductLine sourceProductLine,
            ProductLine targetProductLine,
            String sourceAccountType,
            String targetAccountType,
            String asset,
            long amountUnits,
            String referenceId,
            String reason,
            long sourceUserId,
            long targetUserId) {
        public TransferFundsCommand {
            CoreGuards.rejectIf(
                    transferId <= 0 || amountUnits <= 0 || sourceUserId <= 0 || targetUserId <= 0,
                    "transferId and amountUnits must be positive");
            Objects.requireNonNull(sourceProductLine, "sourceProductLine");
            Objects.requireNonNull(targetProductLine, "targetProductLine");
            CoreGuards.rejectIf(
                    sourceProductLine == targetProductLine && sourceUserId == targetUserId,
                    "source and target product lines must differ");
            sourceAccountType = normalized(sourceAccountType, "sourceAccountType", 32);
            targetAccountType = normalized(targetAccountType, "targetAccountType", 32);
            CoreGuards.rejectIf(
                    productLine(sourceAccountType) != sourceProductLine
                            || productLine(targetAccountType) != targetProductLine,
                    "transfer account type does not match product line");
            asset = normalized(asset, "asset", 20);
            referenceId = text(referenceId, "referenceId", 128, false);
            reason = text(reason, "reason", 256, true);
        }

        private static String normalized(String value, String field, int maximumLength) {
            return text(value, field, maximumLength, false).toUpperCase(Locale.ROOT);
        }

        private static String text(
                String value, String field, int maximumLength, boolean optional) {
            String normalized = value == null ? "" : value.trim();
            if ((!optional && normalized.isEmpty()) || normalized.length() > maximumLength)
                throw new IllegalArgumentException(field + " length is invalid");
            return normalized;
        }

        private static ProductLine productLine(String accountType) {
            return switch (accountType) {
                case "FUNDING", "SPOT" -> ProductLine.SPOT;
                case "USDT_PERPETUAL" -> ProductLine.LINEAR_PERPETUAL;
                case "COIN_PERPETUAL" -> ProductLine.INVERSE_PERPETUAL;
                case "USDT_DELIVERY" -> ProductLine.LINEAR_DELIVERY;
                case "COIN_DELIVERY" -> ProductLine.INVERSE_DELIVERY;
                case "OPTION" -> ProductLine.OPTION;
                default ->
                        throw new IllegalArgumentException(
                                "unsupported transfer account type: " + accountType);
            };
        }
    }

    public record UpdateLeverageCommand(
            String instrumentId,
            CoreMarginMode marginMode,
            long leveragePpm,
            boolean repriceCrossMargin) {
        public UpdateLeverageCommand(
                String instrumentId, CoreMarginMode marginMode, long leveragePpm) {
            this(instrumentId, marginMode, leveragePpm, false);
        }

        public UpdateLeverageCommand {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(instrumentId)
                            || marginMode == null
                            || leveragePpm < 1_000_000L,
                    "invalid leverage command");
        }
    }

    public record UpdatePositionModeCommand(CorePositionMode positionMode) {
        public UpdatePositionModeCommand {
            CoreGuards.rejectIf(positionMode == null, "positionMode is required");
        }
    }

    public record UpdateRiskScanControlCommand(
            long expectedVersion,
            String ruleName,
            boolean enabled,
            long scanDelayMs,
            int scanBatchSize,
            String adminUserId,
            String reason) {
        public UpdateRiskScanControlCommand {
            if (expectedVersion <= 0
                    || CoreGuards.isBlank(ruleName)
                    || ruleName.length() > 128
                    || scanDelayMs < 0
                    || scanBatchSize < 1
                    || scanBatchSize > ExecuteLiquidationBatchCommand.MAX_RISK_SCAN_USERS
                    || CoreGuards.isBlank(adminUserId)
                    || adminUserId.length() > 128
                    || CoreGuards.isBlank(reason)
                    || reason.length() > 500) {
                throw new IllegalArgumentException("invalid risk scan control update");
            }
            ruleName = ruleName.trim();
            adminUserId = adminUserId.trim();
            reason = reason.trim();
        }
    }

    public record UpsertFeePolicyCommand(
            long policyId,
            long policyRevision,
            long userId,
            String instrumentId,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            int sourcePriority,
            boolean active,
            long effectiveFromEpochMillis,
            long expireAtEpochMillis) {
        public UpsertFeePolicyCommand {
            instrumentId =
                    instrumentId == null
                            ? ""
                            : instrumentId.trim().toUpperCase(java.util.Locale.ROOT);
            if (policyId <= 0
                    || policyRevision <= 0
                    || userId <= 0
                    || instrumentId.length() > 64
                    || makerFeeRatePpm < -1_000_000
                    || makerFeeRatePpm > 1_000_000
                    || takerFeeRatePpm < -1_000_000
                    || takerFeeRatePpm > 1_000_000
                    || makerFeeRatePpm > takerFeeRatePpm
                    || sourcePriority < 0
                    || effectiveFromEpochMillis <= 0
                    || expireAtEpochMillis < 0
                    || expireAtEpochMillis > 0 && expireAtEpochMillis <= effectiveFromEpochMillis) {
                throw new IllegalArgumentException("invalid fee policy command");
            }
        }
    }

    /** 由消息类型确定的语义分类，不另占协议字段。 */
    public enum WireMessageKind {
        COMMAND,
        RESPONSE,
        QUERY
    }
}
