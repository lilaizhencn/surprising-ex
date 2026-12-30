package com.surprising.trading.order.service;

import com.surprising.aeron.protocol.CoreOrderStateView;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.CoreTriggerOrderStateView;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.BatchPlaceTriggerOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.trigger.service.TriggerOrderAeronGateway;
import com.surprising.trading.trigger.service.TriggerOrderService;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 开仓自带止盈止损派发器 (Bracket Order / TP-SL Dispatcher)。 恪守 KISS 原则，为主订单自动派发和维护止盈止损触发单。 */
@Service
@Slf4j
public class BracketOrderDispatcher {
    static final int MAX_POSITION_TP_SL_TIERS_PER_TYPE = 5;

    private final TriggerOrderService triggerOrderService;
    private final OrderAeronGateway orderAeronGateway;
    private final TriggerOrderAeronGateway triggerAeronGateway;
    private final Map<Long, PendingBracket> pendingBrackets = new ConcurrentHashMap<>();

    private record PendingBracket(PlaceOrderRequest request, long dispatchedExecutedSteps) {}

    public BracketOrderDispatcher(TriggerOrderService triggerOrderService) {
        this(triggerOrderService, null, null);
    }

    @Autowired
    public BracketOrderDispatcher(
            TriggerOrderService triggerOrderService,
            @Autowired(required = false) OrderAeronGateway orderAeronGateway,
            @Autowired(required = false) TriggerOrderAeronGateway triggerAeronGateway) {
        this.triggerOrderService = triggerOrderService;
        this.orderAeronGateway = orderAeronGateway;
        this.triggerAeronGateway = triggerAeronGateway;
    }

    /** 下单前校验仓位上已有的 TP/SL 档位数，避免主单成交后因超 5 档上限导致 TP/SL 静默失败。 */
    public void validateBracketTierCapacity(PlaceOrderRequest request) {
        if (request == null || !request.hasBracketOrders() || triggerAeronGateway == null) {
            return;
        }
        List<CoreTriggerOrderStateView> openTriggers =
                triggerAeronGateway.openOrders(request.userId(), request.instrumentId(), 0L, 100);
        if (openTriggers == null || openTriggers.isEmpty()) {
            return;
        }
        CoreOrderSide closeSide =
                request.side() == OrderSide.BUY ? CoreOrderSide.SELL : CoreOrderSide.BUY;
        CoreMarginMode marginMode =
                request.marginMode() == MarginMode.ISOLATED
                        ? CoreMarginMode.ISOLATED
                        : CoreMarginMode.CROSS;
        CorePositionSide positionSide =
                switch (PositionSide.defaultIfNull(request.positionSide())) {
                    case LONG -> CorePositionSide.LONG;
                    case SHORT -> CorePositionSide.SHORT;
                    default -> CorePositionSide.NET;
                };
        int tpCount = 0;
        int slCount = 0;
        for (CoreTriggerOrderStateView trigger : openTriggers) {
            if (trigger == null
                    || !trigger.status().open()
                    || !trigger.instrumentId().equalsIgnoreCase(request.instrumentId())
                    || trigger.marginMode() != marginMode
                    || trigger.positionSide() != positionSide
                    || trigger.side() != closeSide) {
                continue;
            }
            if (trigger.triggerType() == CoreTriggerOrderType.TAKE_PROFIT) {
                tpCount++;
            } else if (trigger.triggerType() == CoreTriggerOrderType.STOP_LOSS) {
                slCount++;
            }
        }
        if (request.takeProfitPriceTicks() > 0) {
            Guards.rejectStateIf(
                    tpCount >= MAX_POSITION_TP_SL_TIERS_PER_TYPE,
                    () ->
                            "at most "
                                    + MAX_POSITION_TP_SL_TIERS_PER_TYPE
                                    + " take_profit tiers are allowed per position");
        }
        if (request.stopLossPriceTicks() > 0) {
            Guards.rejectStateIf(
                    slCount >= MAX_POSITION_TP_SL_TIERS_PER_TYPE,
                    () ->
                            "at most "
                                    + MAX_POSITION_TP_SL_TIERS_PER_TYPE
                                    + " stop_loss tiers are allowed per position");
        }
    }

    /** 注册主订单的止盈止损需求。 */
    public void registerBracket(PlaceOrderRequest request, OrderResponse response) {
        if (request == null || !request.hasBracketOrders() || response == null) {
            return;
        }
        if (response.status() == OrderStatus.REJECTED
                || response.status() == OrderStatus.CANCELED) {
            return;
        }
        // 如果主订单直接成交了部分或全部（例如市价单、IOC 或直接匹配的限价单）
        long executed = Math.max(0L, response.executedQuantitySteps());
        if (executed > 0) {
            deployBracketTriggers(request, executed);
        }
        // 如果还有剩余挂单未成交，暂存主订单信息以备后续成交触发
        if (response.remainingQuantitySteps() > 0 && response.status() != OrderStatus.FILLED) {
            pendingBrackets.put(response.orderId(), new PendingBracket(request, executed));
        }
    }

    /** 当主订单发生新成交时调用。 */
    public void onOrderFill(long orderId, long newFilledSteps) {
        PendingBracket pending = pendingBrackets.get(orderId);
        if (pending != null && newFilledSteps > 0) {
            pendingBrackets.put(
                    orderId,
                    new PendingBracket(
                            pending.request(), pending.dispatchedExecutedSteps() + newFilledSteps));
            deployBracketTriggers(pending.request(), newFilledSteps);
        }
    }

    /** 当主订单终态（完成或撤销）时注销。 */
    public void onOrderTerminal(long orderId) {
        pendingBrackets.remove(orderId);
    }

    /** 定时对账挂单中的 Bracket 主订单，补发新增成交对应的止盈止损触发单并清理终态记录。 */
    public void reconcilePendingBrackets() {
        if (pendingBrackets.isEmpty() || orderAeronGateway == null) {
            return;
        }
        for (Map.Entry<Long, PendingBracket> entry : List.copyOf(pendingBrackets.entrySet())) {
            long orderId = entry.getKey();
            PendingBracket pending = entry.getValue();
            if (pending == null) {
                pendingBrackets.remove(orderId);
                continue;
            }
            CoreOrderStateView state;
            try {
                state = orderAeronGateway.orderState(pending.request().userId(), orderId);
            } catch (Exception ex) {
                log.debug(
                        "Skip pending bracket reconcile for order {}: {}",
                        orderId,
                        ex.getMessage());
                continue;
            }
            if (state == null) {
                pendingBrackets.remove(orderId);
                continue;
            }
            long delta = state.executedQuantitySteps() - pending.dispatchedExecutedSteps();
            if (delta > 0) {
                pendingBrackets.put(
                        orderId,
                        new PendingBracket(pending.request(), state.executedQuantitySteps()));
                deployBracketTriggers(pending.request(), delta);
            }
            if (state.remainingQuantitySteps() <= 0
                    || "FILLED".equals(state.status())
                    || "CANCELED".equals(state.status())
                    || "REJECTED".equals(state.status())) {
                pendingBrackets.remove(orderId);
            }
        }
    }

    private void deployBracketTriggers(PlaceOrderRequest request, long quantitySteps) {
        OrderSide closeSide = request.side() == OrderSide.BUY ? OrderSide.SELL : OrderSide.BUY;
        String ocoGroupId = boundedId("oco-", request.clientOrderId(), System.currentTimeMillis());
        boolean hasTp = request.takeProfitPriceTicks() > 0;
        boolean hasSl = request.stopLossPriceTicks() > 0;
        if (hasTp && hasSl) {
            PlaceTriggerOrderRequest tpReq =
                    buildTriggerRequest(
                            request,
                            quantitySteps,
                            closeSide,
                            ocoGroupId,
                            TriggerOrderType.TAKE_PROFIT,
                            request.takeProfitPriceTicks());
            PlaceTriggerOrderRequest slReq =
                    buildTriggerRequest(
                            request,
                            quantitySteps,
                            closeSide,
                            ocoGroupId,
                            TriggerOrderType.STOP_LOSS,
                            request.stopLossPriceTicks());
            try {
                var stage =
                        triggerOrderService.placeBatchAsync(
                                new BatchPlaceTriggerOrderRequest(List.of(tpReq, slReq), true));
                if (stage != null) {
                    stage.whenComplete((res, ex) -> {
                        if (ex != null) {
                            log.warn(
                                    "Failed to place atomic bracket OCO triggers for order {}: {}",
                                    request.clientOrderId(),
                                    ex.getMessage());
                        } else {
                            log.info(
                                    "Bracket OCO TP/SL placed: userId={}, instrumentId={}, tp={},"
                                            + " sl={}, qty={}",
                                    request.userId(),
                                    request.instrumentId(),
                                    request.takeProfitPriceTicks(),
                                    request.stopLossPriceTicks(),
                                    quantitySteps);
                        }
                    });
                }
            } catch (Exception ex) {
                log.warn(
                        "Failed to dispatch atomic bracket OCO triggers for order {}: {}",
                        request.clientOrderId(),
                        ex.getMessage());
            }
            return;
        }
        if (hasTp) {
            placeSingleTriggerAsync(
                    request,
                    buildTriggerRequest(
                            request,
                            quantitySteps,
                            closeSide,
                            null,
                            TriggerOrderType.TAKE_PROFIT,
                            request.takeProfitPriceTicks()));
        }
        if (hasSl) {
            placeSingleTriggerAsync(
                    request,
                    buildTriggerRequest(
                            request,
                            quantitySteps,
                            closeSide,
                            null,
                            TriggerOrderType.STOP_LOSS,
                            request.stopLossPriceTicks()));
        }
    }

    private PlaceTriggerOrderRequest buildTriggerRequest(
            PlaceOrderRequest request,
            long quantitySteps,
            OrderSide closeSide,
            String ocoGroupId,
            TriggerOrderType type,
            long priceTicks) {
        boolean takeProfit = type == TriggerOrderType.TAKE_PROFIT;
        String clientId =
                boundedId(
                        takeProfit ? "tp-" : "sl-",
                        request.clientOrderId(),
                        Math.floorMod(System.nanoTime(), 1_000_000L));
        return new PlaceTriggerOrderRequest(
                request.userId(),
                clientId,
                ocoGroupId,
                request.instrumentId(),
                closeSide,
                type,
                priceTicks,
                null,
                null,
                OrderType.MARKET,
                TimeInForce.IOC,
                0L,
                quantitySteps,
                request.marginMode(),
                request.positionSide(),
                null,
                request.tpSlPriceSource());
    }

    private void placeSingleTriggerAsync(
            PlaceOrderRequest request, PlaceTriggerOrderRequest triggerRequest) {
        boolean takeProfit = triggerRequest.triggerType() == TriggerOrderType.TAKE_PROFIT;
        try {
            var stage = triggerOrderService.placeAsync(triggerRequest);
            if (stage != null) {
                stage.whenComplete((res, ex) -> {
                    if (ex != null) {
                        log.warn(
                                takeProfit
                                        ? "Failed to place bracket TP trigger for order {}: {}"
                                        : "Failed to place bracket SL trigger for order {}: {}",
                                request.clientOrderId(),
                                ex.getMessage());
                    } else {
                        log.info(
                                takeProfit
                                        ? "Bracket TP trigger placed: userId={}, instrumentId={},"
                                                + " price={}, qty={}"
                                        : "Bracket SL trigger placed: userId={}, instrumentId={},"
                                                + " price={}, qty={}",
                                request.userId(),
                                request.instrumentId(),
                                triggerRequest.triggerPriceTicks(),
                                triggerRequest.quantitySteps());
                    }
                });
            }
        } catch (Exception ex) {
            log.warn(
                    takeProfit
                            ? "Failed to dispatch bracket TP trigger for order {}: {}"
                            : "Failed to dispatch bracket SL trigger for order {}: {}",
                    request.clientOrderId(),
                    ex.getMessage());
        }
    }

    private static String boundedId(String prefix, String clientOrderId, long suffix) {
        String base = Objects.requireNonNullElse(clientOrderId, "");
        String tail = "-" + suffix;
        int maxBaseLength = 64 - prefix.length() - tail.length();
        if (base.length() > maxBaseLength) {
            String hash = Integer.toHexString(base.hashCode());
            int headLength = Math.max(0, maxBaseLength - 1 - hash.length());
            base = base.substring(0, headLength) + "-" + hash;
        }
        return prefix + base + tail;
    }
}
