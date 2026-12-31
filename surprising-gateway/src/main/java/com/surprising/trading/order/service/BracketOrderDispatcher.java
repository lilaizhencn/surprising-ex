package com.surprising.trading.order.service;

import com.surprising.aeron.protocol.CoreOrderStateView;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.CoreTriggerOrderStateView;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.BatchPlaceTriggerOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.trigger.service.TriggerOrderAeronGateway;
import com.surprising.trading.trigger.service.TriggerOrderService;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** 开仓自带止盈止损派发器 (Bracket Order / TP-SL Dispatcher)。 支持 Valkey/Redis 持久化与未成交挂单 TP/SL 增删改查。 */
@Service
@Slf4j
public class BracketOrderDispatcher {
    static final int MAX_POSITION_TP_SL_TIERS_PER_TYPE = 5;

    private final TriggerOrderService triggerOrderService;
    private final OrderAeronGateway orderAeronGateway;
    private final TriggerOrderAeronGateway triggerAeronGateway;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final TradingOrderProperties orderProperties;
    private final Map<Long, PendingBracket> pendingBrackets = new ConcurrentHashMap<>();

    public record PendingBracketView(
            long orderId,
            long userId,
            String instrumentId,
            OrderSide side,
            long takeProfitPriceTicks,
            long stopLossPriceTicks,
            TriggerPriceSource tpSlPriceSource) {}

    record StoredBracket(
            long orderId,
            long userId,
            String clientOrderId,
            String instrumentId,
            OrderSide side,
            MarginMode marginMode,
            PositionSide positionSide,
            long takeProfitPriceTicks,
            long stopLossPriceTicks,
            TriggerPriceSource tpSlPriceSource,
            long dispatchedExecutedSteps) {
        PlaceOrderRequest toRequest() {
            return new PlaceOrderRequest(
                    userId,
                    clientOrderId,
                    instrumentId,
                    side,
                    OrderType.LIMIT,
                    TimeInForce.GTC,
                    0L,
                    1L,
                    marginMode == null ? MarginMode.CROSS : marginMode,
                    positionSide == null ? PositionSide.NET : positionSide,
                    false,
                    false,
                    null,
                    takeProfitPriceTicks,
                    stopLossPriceTicks,
                    tpSlPriceSource == null ? TriggerPriceSource.MARK : tpSlPriceSource,
                    SelfTradePreventionMode.NONE);
        }
    }

    private record PendingBracket(PlaceOrderRequest request, long dispatchedExecutedSteps) {}

    public BracketOrderDispatcher(TriggerOrderService triggerOrderService) {
        this(triggerOrderService, null, null, null, null, null);
    }

    public BracketOrderDispatcher(
            TriggerOrderService triggerOrderService,
            OrderAeronGateway orderAeronGateway,
            TriggerOrderAeronGateway triggerAeronGateway) {
        this(triggerOrderService, orderAeronGateway, triggerAeronGateway, null, null, null);
    }

    @Autowired
    public BracketOrderDispatcher(
            TriggerOrderService triggerOrderService,
            @Autowired(required = false) OrderAeronGateway orderAeronGateway,
            @Autowired(required = false) TriggerOrderAeronGateway triggerAeronGateway,
            @Autowired(required = false) StringRedisTemplate redis,
            @Autowired(required = false) ObjectMapper objectMapper,
            @Autowired(required = false) TradingOrderProperties orderProperties) {
        this.triggerOrderService = triggerOrderService;
        this.orderAeronGateway = orderAeronGateway;
        this.triggerAeronGateway = triggerAeronGateway;
        this.redis = redis;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.orderProperties = orderProperties;
    }

    private String redisKey() {
        String product =
                orderProperties != null && orderProperties.getProductLine() != null
                        ? orderProperties.getProductLine().name()
                        : "DEFAULT";
        return "surprising:brackets:" + product + ":pending";
    }

    @PostConstruct
    void hydrateFromValkey() {
        if (redis == null) {
            return;
        }
        try {
            Map<Object, Object> entries = redis.opsForHash().entries(redisKey());
            if (entries == null) {
                return;
            }
            java.util.Set<Long> liveIds = new java.util.HashSet<>();
            int restored = 0;
            for (Map.Entry<Object, Object> entry : entries.entrySet()) {
                if (entry.getValue() == null) continue;
                try {
                    StoredBracket stored =
                            objectMapper.readValue(
                                    String.valueOf(entry.getValue()), StoredBracket.class);
                    if (stored != null && stored.orderId() > 0 && stored.userId() > 0) {
                        liveIds.add(stored.orderId());
                        pendingBrackets.put(
                                stored.orderId(),
                                new PendingBracket(
                                        stored.toRequest(), stored.dispatchedExecutedSteps()));
                        restored++;
                    }
                } catch (Exception ex) {
                    log.warn("Failed to deserialize persisted bracket {}: {}", entry.getKey(), ex.getMessage());
                }
            }
            pendingBrackets.keySet().removeIf(id -> !liveIds.contains(id));
            if (restored > 0) {
                log.debug("Synced {} pending bracket orders from Valkey ({})", restored, redisKey());
            }
        } catch (Exception ex) {
            log.warn("Failed to hydrate pending brackets from Valkey: {}", ex.getMessage());
        }
    }

    private void savePending(long orderId, PendingBracket pending) {
        pendingBrackets.put(orderId, pending);
        if (redis == null) {
            return;
        }
        try {
            PlaceOrderRequest req = pending.request();
            StoredBracket stored =
                    new StoredBracket(
                            orderId,
                            req.userId(),
                            req.clientOrderId(),
                            req.instrumentId(),
                            req.side(),
                            req.marginMode(),
                            req.positionSide(),
                            req.takeProfitPriceTicks(),
                            req.stopLossPriceTicks(),
                            req.tpSlPriceSource(),
                            pending.dispatchedExecutedSteps());
            redis.opsForHash()
                    .put(redisKey(), Long.toString(orderId), objectMapper.writeValueAsString(stored));
        } catch (Exception ex) {
            log.warn("Failed to persist pending bracket {} to Valkey: {}", orderId, ex.getMessage());
        }
    }

    private void removePending(long orderId) {
        pendingBrackets.remove(orderId);
        if (redis == null) {
            return;
        }
        try {
            redis.opsForHash().delete(redisKey(), Long.toString(orderId));
        } catch (Exception ex) {
            log.warn("Failed to delete pending bracket {} from Valkey: {}", orderId, ex.getMessage());
        }
    }

    /** 查询指定用户当前未成交委托绑定的止盈止损列表（多网关直读 Valkey，单测/无 Redis 自动回退本地）。 */
    public List<PendingBracketView> listPendingBrackets(long userId, String instrumentId) {
        Guards.rejectIf(userId <= 0, "userId must be positive");
        if (redis != null) {
            hydrateFromValkey();
        }
        List<PendingBracketView> result = new ArrayList<>();
        for (Map.Entry<Long, PendingBracket> entry : pendingBrackets.entrySet()) {
            PlaceOrderRequest req = entry.getValue().request();
            if (req.userId() != userId) {
                continue;
            }
            if (instrumentId != null
                    && !instrumentId.isBlank()
                    && !req.instrumentId().equalsIgnoreCase(instrumentId.trim())) {
                continue;
            }
            result.add(toView(entry.getKey(), req));
        }
        return result;
    }

    /** 改单（Amend / Replace）成功生成新 orderId 时，自动将原订单绑定的 TP/SL 迁移到新订单并同步 Valkey。 */
    public void migrateBracket(long originalOrderId, long replacementOrderId, CoreOrderStateView placedView) {
        if (originalOrderId <= 0 || replacementOrderId <= 0 || originalOrderId == replacementOrderId) {
            return;
        }
        if (redis != null && !pendingBrackets.containsKey(originalOrderId)) {
            hydrateFromValkey();
        }
        PendingBracket existing = pendingBrackets.get(originalOrderId);
        if (existing == null) {
            return;
        }
        removePending(originalOrderId);
        if (placedView == null || "REJECTED".equals(placedView.status()) || "CANCELED".equals(placedView.status())) {
            return;
        }
        PlaceOrderRequest oldReq = existing.request();
        PlaceOrderRequest migratedReq =
                new PlaceOrderRequest(
                        oldReq.userId(),
                        placedView.clientOrderId() != null ? placedView.clientOrderId() : oldReq.clientOrderId(),
                        oldReq.instrumentId(),
                        oldReq.side(),
                        OrderType.LIMIT,
                        TimeInForce.GTC,
                        placedView.priceTicks(),
                        placedView.quantitySteps(),
                        oldReq.marginMode(),
                        oldReq.positionSide(),
                        false,
                        false,
                        null,
                        oldReq.takeProfitPriceTicks(),
                        oldReq.stopLossPriceTicks(),
                        oldReq.tpSlPriceSource(),
                        SelfTradePreventionMode.NONE);
        long executedNow = Math.max(0L, placedView.executedQuantitySteps());
        if (executedNow > 0) {
            deployBracketTriggers(migratedReq, executedNow);
        }
        if (placedView.remainingQuantitySteps() > 0 && !"FILLED".equals(placedView.status())) {
            savePending(replacementOrderId, new PendingBracket(migratedReq, executedNow));
        }
    }

    /** 为未成交限价开仓单新增或修改绑定的止盈止损价格。 */
    public PendingBracketView upsertBracket(
            long userId,
            long orderId,
            long takeProfitPriceTicks,
            long stopLossPriceTicks,
            TriggerPriceSource priceSource) {
        Guards.rejectIf(userId <= 0 || orderId <= 0, "userId and orderId must be positive");
        Guards.rejectIf(
                takeProfitPriceTicks < 0 || stopLossPriceTicks < 0,
                "TP/SL prices must be non-negative");
        if (takeProfitPriceTicks == 0 && stopLossPriceTicks == 0) {
            removePending(orderId);
            return null;
        }
        Guards.rejectStateIf(orderAeronGateway == null, "order gateway unavailable");
        CoreOrderStateView order = orderAeronGateway.orderState(userId, orderId);
        Guards.rejectIf(order == null || order.userId() != userId, "open order not found");
        Guards.rejectStateIf(
                order.remainingQuantitySteps() <= 0
                        || "FILLED".equals(order.status())
                        || "CANCELED".equals(order.status())
                        || "REJECTED".equals(order.status()),
                "order is no longer open");
        Guards.rejectIf(
                order.reduceOnly(), "bracket orders cannot be set on reduce-only orders");
        long refPrice = order.priceTicks();
        if (refPrice > 0) {
            if (order.side() == CoreOrderSide.BUY) {
                Guards.rejectIf(
                        takeProfitPriceTicks > 0 && takeProfitPriceTicks <= refPrice,
                        "take-profit price must be greater than order price for BUY orders");
                Guards.rejectIf(
                        stopLossPriceTicks > 0 && stopLossPriceTicks >= refPrice,
                        "stop-loss price must be less than order price for BUY orders");
            } else {
                Guards.rejectIf(
                        takeProfitPriceTicks > 0 && takeProfitPriceTicks >= refPrice,
                        "take-profit price must be less than order price for SELL orders");
                Guards.rejectIf(
                        stopLossPriceTicks > 0 && stopLossPriceTicks <= refPrice,
                        "stop-loss price must be greater than order price for SELL orders");
            }
        }
        PlaceOrderRequest updatedReq =
                new PlaceOrderRequest(
                        userId,
                        order.clientOrderId(),
                        order.instrumentId(),
                        order.side() == CoreOrderSide.BUY ? OrderSide.BUY : OrderSide.SELL,
                        OrderType.LIMIT,
                        TimeInForce.GTC,
                        order.priceTicks(),
                        order.quantitySteps(),
                        order.marginMode() == CoreMarginMode.ISOLATED
                                ? MarginMode.ISOLATED
                                : MarginMode.CROSS,
                        switch (order.positionSide()) {
                            case LONG -> PositionSide.LONG;
                            case SHORT -> PositionSide.SHORT;
                            default -> PositionSide.NET;
                        },
                        false,
                        false,
                        null,
                        takeProfitPriceTicks,
                        stopLossPriceTicks,
                        priceSource == null ? TriggerPriceSource.MARK : priceSource,
                        SelfTradePreventionMode.NONE);
        validateBracketTierCapacity(updatedReq);
        PendingBracket existing = pendingBrackets.get(orderId);
        long dispatched =
                existing != null
                        ? existing.dispatchedExecutedSteps()
                        : Math.max(0L, order.executedQuantitySteps());
        savePending(orderId, new PendingBracket(updatedReq, dispatched));
        return toView(orderId, updatedReq);
    }

    /** 取消未成交委托上绑定的止盈止损。 */
    public boolean deleteBracket(long userId, long orderId) {
        Guards.rejectIf(userId <= 0 || orderId <= 0, "userId and orderId must be positive");
        PendingBracket existing = pendingBrackets.get(orderId);
        if (existing == null) {
            return false;
        }
        Guards.rejectIf(existing.request().userId() != userId, "bracket order not found");
        removePending(orderId);
        return true;
    }

    private static PendingBracketView toView(long orderId, PlaceOrderRequest req) {
        return new PendingBracketView(
                orderId,
                req.userId(),
                req.instrumentId(),
                req.side(),
                req.takeProfitPriceTicks(),
                req.stopLossPriceTicks(),
                req.tpSlPriceSource() == null ? TriggerPriceSource.MARK : req.tpSlPriceSource());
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
        // 如果还有剩余挂单未成交，暂存主订单信息以备后续成交触发（同步写入 Valkey）
        if (response.remainingQuantitySteps() > 0 && response.status() != OrderStatus.FILLED) {
            savePending(response.orderId(), new PendingBracket(request, executed));
        }
    }

    /** 当主订单发生新成交时调用。 */
    public void onOrderFill(long orderId, long newFilledSteps) {
        PendingBracket pending = pendingBrackets.get(orderId);
        if (pending != null && newFilledSteps > 0) {
            savePending(
                    orderId,
                    new PendingBracket(
                            pending.request(), pending.dispatchedExecutedSteps() + newFilledSteps));
            deployBracketTriggers(pending.request(), newFilledSteps);
        }
    }

    /** 当主订单终态（完成或撤销）时注销。 */
    public void onOrderTerminal(long orderId) {
        removePending(orderId);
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
                removePending(orderId);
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
                removePending(orderId);
                continue;
            }
            long delta = state.executedQuantitySteps() - pending.dispatchedExecutedSteps();
            if (delta > 0) {
                savePending(
                        orderId,
                        new PendingBracket(pending.request(), state.executedQuantitySteps()));
                deployBracketTriggers(pending.request(), delta);
            }
            if (state.remainingQuantitySteps() <= 0
                    || "FILLED".equals(state.status())
                    || "CANCELED".equals(state.status())
                    || "REJECTED".equals(state.status())) {
                removePending(orderId);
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
