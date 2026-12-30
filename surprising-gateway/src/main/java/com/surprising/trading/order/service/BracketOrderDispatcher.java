package com.surprising.trading.order.service;

import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.BatchPlaceTriggerOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.trigger.service.TriggerOrderService;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 开仓自带止盈止损派发器 (Bracket Order / TP-SL Dispatcher)。 恪守 KISS 原则，为主订单自动派发和维护止盈止损触发单。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BracketOrderDispatcher {
    private final TriggerOrderService triggerOrderService;
    private final Map<Long, PlaceOrderRequest> pendingBrackets = new ConcurrentHashMap<>();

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
        if (response.executedQuantitySteps() > 0) {
            deployBracketTriggers(request, response.executedQuantitySteps());
        }
        // 如果还有剩余挂单未成交，暂存主订单信息以备后续成交触发
        if (response.remainingQuantitySteps() > 0 && response.status() != OrderStatus.FILLED) {
            pendingBrackets.put(response.orderId(), request);
        }
    }

    /** 当主订单发生新成交时调用。 */
    public void onOrderFill(long orderId, long newFilledSteps) {
        PlaceOrderRequest request = pendingBrackets.get(orderId);
        if (request != null && newFilledSteps > 0) {
            deployBracketTriggers(request, newFilledSteps);
        }
    }

    /** 当主订单终态（完成或撤销）时注销。 */
    public void onOrderTerminal(long orderId) {
        pendingBrackets.remove(orderId);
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
