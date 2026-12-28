package com.surprising.liquidation.provider.service;

import com.surprising.aeron.client.AeronLifecycleRetry;
import com.surprising.aeron.protocol.CoreMessageType;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.PlaceOrderCommand;
import com.surprising.aeron.protocol.TradingCommandCodec;
import com.surprising.liquidation.api.model.*;
import com.surprising.liquidation.api.model.LiquidationModels.*;
import com.surprising.liquidation.provider.config.LiquidationProperties;
import com.surprising.liquidation.provider.model.CoreLiquidationProjection;
import com.surprising.liquidation.provider.repository.CoreLiquidationProjectionRepository;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.model.StableOrderIdentity;
import com.surprising.trading.order.service.OrderAeronGateway;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class LiquidationService {
    private final LiquidationProperties properties;
    private final LiquidationAeronGateway aeron;
    private final CoreLiquidationProjectionRepository projections;
    private final OrderAeronGateway orderAeron;
    private final AeronLifecycleRetry lifecycleRetry = AeronLifecycleRetry.shared();
    private long nextRiskScanAtNanos;

    public LiquidationService(
            LiquidationProperties properties,
            LiquidationAeronGateway aeron,
            CoreLiquidationProjectionRepository projections) {
        this(properties, aeron, projections, null);
    }

    @Autowired
    public LiquidationService(
            LiquidationProperties properties,
            LiquidationAeronGateway aeron,
            CoreLiquidationProjectionRepository projections,
            @Autowired(required = false) OrderAeronGateway orderAeron) {
        this.properties = properties;
        this.aeron = aeron;
        this.projections = projections;
        this.orderAeron = orderAeron;
    }

    private final java.util.concurrent.atomic.AtomicBoolean working =
            new java.util.concurrent.atomic.AtomicBoolean();

    public WorkCycle processWork() {
        if (!working.compareAndSet(false, true)) return new WorkCycle(false, 0, 0, 0, 0, 0);
        try {
            return lifecycleRetry.execute(this::processWorkInternal);
        } finally {
            working.set(false);
        }
    }

    private WorkCycle processWorkInternal() {
        if (!properties.getExecution().isEnabled()) return new WorkCycle(false, 0, 0, 0, 0, 0);
        long feeRatePpm = properties.getExecution().getLiquidationFeeRatePpm();
        long cursor = 0;
        boolean riskScanContinued = false;
        long scanStartedAtNanos = System.nanoTime();
        if (scanStartedAtNanos >= nextRiskScanAtNanos) {
            var control = aeron.riskScanControl();
            if (control.enabled()) {
                // Core selects its current cursor and advances both risk and TP/SL work.
                // A liquidation work query exposes risk work only and cannot drive trigger-only
                // scans.
                aeron.continueRiskScan(control.scanBatchSize());
                riskScanContinued = true;
            }
            nextRiskScanAtNanos = deadline(scanStartedAtNanos, control.scanDelayMs());
        }
        int offered = 0;
        int applied = 0;
        int pending = 0;
        int obsolete = 0;
        int processedOrders = 0;
        for (int page = 0; page < properties.getCoordinator().getMaxPagesPerRun(); page++) {
            var work =
                    aeron.work(
                            cursor,
                            properties.getCoordinator().getWorkBatchSize(),
                            properties.getCoordinator().getMaxWorkBytes());
            validateWork(work, cursor);
            if (work.actions().isEmpty()) break;
            attemptBookAuctions(work.actions());
            var result = aeron.executeBatch(work, feeRatePpm, 0);
            offered = Math.addExact(offered, result.offeredActions());
            applied = Math.addExact(applied, result.appliedActions());
            pending = Math.addExact(pending, result.pendingActions());
            obsolete = Math.addExact(obsolete, result.obsoleteActions());
            processedOrders = Math.addExact(processedOrders, result.processedOrders());
            if (work.complete()) break;
            cursor = work.nextCursorLiquidationId();
        }
        return new WorkCycle(
                riskScanContinued, offered, applied, pending, obsolete, processedOrders);
    }

    /**
     * 盘口 IOC 竞价清算（Liquidation Auction）：在场外按标记价兜底平仓前，先向真实盘口发送
     * Reduce-Only IOC 限价单消化市场流动性；未成交部分随即由 Core 场外强平 + 保险基金 + ADL 兜底。
     */
    private void attemptBookAuctions(List<CoreLiquidationActionView> actions) {
        if (!properties.getExecution().isBookAuctionEnabled() || orderAeron == null) {
            return;
        }
        long bandBps = properties.getExecution().getBookAuctionPriceBandBps();
        var productLine = properties.getProductLine();
        for (CoreLiquidationActionView action : actions) {
            if (!"PLANNED".equals(action.status())
                    || action.closeQuantitySteps() <= 0
                    || action.markPriceTicks() <= 0
                    || action.signedQuantitySteps() == 0) {
                continue;
            }
            CoreOrderSide side =
                    action.signedQuantitySteps() > 0 ? CoreOrderSide.SELL : CoreOrderSide.BUY;
            long limitPriceTicks =
                    computeAuctionLimitPriceTicks(side, action.markPriceTicks(), bandBps);
            String clientOrderId = "liq-ioc:" + action.liquidationId();
            long orderId =
                    StableOrderIdentity.orderId(productLine, action.userId(), clientOrderId);
            UUID commandId =
                    StableOrderIdentity.commandId(productLine, action.userId(), clientOrderId);
            PlaceOrderCommand cmd =
                    new PlaceOrderCommand(
                            orderId,
                            action.instrumentId(),
                            side,
                            limitPriceTicks,
                            action.closeQuantitySteps(),
                            true,
                            action.marginMode(),
                            action.positionSide(),
                            CoreOrderType.LIMIT,
                            CoreTimeInForce.IOC,
                            false,
                            clientOrderId);
            try {
                orderAeron.commandOutcome(
                        CoreMessageType.PLACE_ORDER,
                        commandId,
                        action.userId(),
                        TradingCommandCodec.encodePlaceOrder(cmd));
            } catch (RuntimeException ex) {
                log.debug(
                        "Liquidation IOC book auction skipped/fallback to off-book: liqId={} err={}",
                        action.liquidationId(),
                        ex.getMessage());
            }
            attemptTakeoverAccountHandoff(productLine, action, side);
        }
    }

    /**
     * 独立强平接管账户（Liquidation/Insurance Account）：若配置了 takeoverAccountUserId (>0)，
     * 在盘口 IOC 竞价后由接管账户在标记价挂单承接剩余敞口，隔离平台方向性敞口与保险基金直扣。
     */
    private void attemptTakeoverAccountHandoff(
            com.surprising.product.api.ProductLine productLine,
            CoreLiquidationActionView action,
            CoreOrderSide liquidatedSide) {
        long takeoverUid = properties.getExecution().getTakeoverAccountUserId();
        if (takeoverUid <= 0L || takeoverUid == action.userId() || orderAeron == null) {
            return;
        }
        CoreOrderSide takeoverSide =
                liquidatedSide == CoreOrderSide.SELL ? CoreOrderSide.BUY : CoreOrderSide.SELL;
        String takeoverCid = "liq-takeover:" + action.liquidationId();
        long takeoverOrderId =
                StableOrderIdentity.orderId(productLine, takeoverUid, takeoverCid);
        UUID takeoverCmdId =
                StableOrderIdentity.commandId(productLine, takeoverUid, takeoverCid);
        PlaceOrderCommand takeoverOrder =
                new PlaceOrderCommand(
                        takeoverOrderId,
                        action.instrumentId(),
                        takeoverSide,
                        action.markPriceTicks(),
                        action.closeQuantitySteps(),
                        false,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        CoreOrderType.LIMIT,
                        CoreTimeInForce.IOC,
                        false,
                        takeoverCid);
        try {
            orderAeron.commandOutcome(
                    CoreMessageType.PLACE_ORDER,
                    takeoverCmdId,
                    takeoverUid,
                    TradingCommandCodec.encodePlaceOrder(takeoverOrder));
        } catch (RuntimeException ex) {
            log.debug(
                    "Liquidation takeover account handoff skipped: liqId={} takeoverUid={} err={}",
                    action.liquidationId(),
                    takeoverUid,
                    ex.getMessage());
        }
    }

    static long computeAuctionLimitPriceTicks(
            CoreOrderSide side, long markPriceTicks, long bandBps) {
        Guards.rejectIf(markPriceTicks <= 0 || bandBps < 0, "invalid auction price input");
        if (bandBps == 0) return markPriceTicks;
        if (side == CoreOrderSide.SELL) {
            long factor = Math.max(1L, 10_000L - bandBps);
            return Math.max(1L, Math.multiplyExact(markPriceTicks, factor) / 10_000L);
        }
        long factor = Math.addExact(10_000L, bandBps);
        return Math.max(1L, Math.addExact(Math.multiplyExact(markPriceTicks, factor), 9_999L) / 10_000L);
    }

    private static long deadline(long nowNanos, long delayMs) {
        long delayNanos = TimeUnit.MILLISECONDS.toNanos(delayMs);
        try {
            return Math.addExact(nowNanos, delayNanos);
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    private void validateWork(
            com.surprising.aeron.protocol.CoreProtocolModels.CoreLiquidationWorkView work,
            long requestedCursor) {
        Guards.rejectStateIf(
                work.productLine() != properties.getProductLine(),
                "Core liquidation work ProductLine mismatch");
        Guards.rejectStateIf(
                !work.resolutions().isEmpty(),
                "Core liquidation execution query returned resolution work");
        Guards.rejectStateIf(
                !work.complete() && work.nextCursorLiquidationId() == requestedCursor,
                "Core liquidation work cursor did not advance");
        long expectedCursor =
                work.actions().isEmpty()
                        ? requestedCursor
                        : work.actions().getLast().liquidationId();
        Guards.rejectStateIf(
                work.nextCursorLiquidationId() != expectedCursor,
                "Core liquidation work cursor gap");
        for (CoreLiquidationActionView action : work.actions()) {
            boolean ordered = "ORDERED".equals(action.status());
            Guards.rejectStateIf(
                    !ordered && !"PLANNED".equals(action.status())
                            || ordered != (action.cursorOrderId() > 0),
                    "Core liquidation work status/cursor mismatch");
        }
    }

    public LiquidationOrderQueryResponse orders(Long userId, int limit) {
        return orders(userId, limit, null, null);
    }

    public LiquidationOrderQueryResponse orders(
            Long userId, int limit, String cursor, String sort) {
        int normalizedLimit = normalizeLimit(limit);
        var page =
                projections.page(
                        properties.getProductLine().name(), userId, normalizedLimit, cursor, sort);
        List<LiquidationOrderResponse> rows =
                page.items().stream().map(LiquidationService::response).toList();
        return new LiquidationOrderQueryResponse(
                rows.size(), rows, page.nextCursor(), page.hasMore(), page.sort(), normalizedLimit);
    }

    public LiquidationOrderQueryResponse ordersByCandidate(long candidateId) {
        List<LiquidationOrderResponse> rows =
                projections
                        .byLiquidationId(properties.getProductLine().name(), candidateId)
                        .stream()
                        .map(LiquidationService::response)
                        .toList();
        return new LiquidationOrderQueryResponse(rows.size(), rows);
    }

    private static LiquidationOrderResponse response(CoreLiquidationProjection value) {
        OrderSide side = value.signedQuantitySteps() > 0 ? OrderSide.SELL : OrderSide.BUY;
        return new LiquidationOrderResponse(
                value.liquidationId(),
                value.liquidationId(),
                value.liquidationId(),
                value.userId(),
                value.instrumentId(),
                marginMode(value),
                positionSide(value),
                side,
                value.closeQuantitySteps(),
                value.executionPriceTicks(),
                value.liquidationFeeRatePpm(),
                value.liquidationFeeUnits(),
                status(value.status()),
                "AERON_CORE_" + value.status(),
                value.updatedAt());
    }

    private static MarginMode marginMode(CoreLiquidationProjection value) {
        return switch (value.marginMode()) {
            case CROSS -> MarginMode.CROSS;
            case ISOLATED -> MarginMode.ISOLATED;
        };
    }

    private static PositionSide positionSide(CoreLiquidationProjection value) {
        return switch (value.positionSide()) {
            case NET -> PositionSide.NET;
            case LONG -> PositionSide.LONG;
            case SHORT -> PositionSide.SHORT;
        };
    }

    private static LiquidationOrderStatus status(String value) {
        return switch (value) {
            case "PLANNED", "ORDERED" -> LiquidationOrderStatus.SUBMITTED;
            case "COMPLETED", "INSURANCE_REQUIRED", "ADL_REQUIRED" -> LiquidationOrderStatus.FILLED;
            case "CANCELED" -> LiquidationOrderStatus.CANCELED;
            default -> LiquidationOrderStatus.FAILED;
        };
    }

    private static int normalizeLimit(int limit) {
        Guards.rejectIf(limit < 1 || limit > 1_000, "limit must be in [1,1000]");
        return limit;
    }

    public record WorkCycle(
            boolean riskScanContinued,
            int offered,
            int applied,
            int pending,
            int obsolete,
            int processedOrders) {}
}
