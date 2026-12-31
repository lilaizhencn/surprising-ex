package com.surprising.trading.order.service;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.order.model.GridStrategyModels.*;
import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@Slf4j
public class GridStrategyService {
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_RUNNING = "RUNNING";
    private static final String STATUS_PAUSED = "PAUSED";
    private static final String STATUS_STOPPED = "STOPPED";
    private static final String STATUS_PLACED = "PLACED";
    private static final String STATUS_FILLED = "FILLED";
    private static final String STATUS_CANCELED = "CANCELED";
    static final int MAX_LIVE_STRATEGIES_PER_INSTRUMENT = 3;
    static final int MAX_LIVE_STRATEGIES_PER_USER = 10;

    record StoredGridStrategy(
            GridStrategyRecord record,
            List<GridLevel> levels,
            Map<Integer, String> levelClientOrderIds) {}

    private final OrderService orderService;
    private final OrderQueryService orderQueries;
    private final OrderAeronGateway orderAeronGateway;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final TradingOrderProperties orderProperties;
    private final AtomicLong strategyIdGenerator =
            new AtomicLong(System.currentTimeMillis() % 10000000);
    private final AtomicLong orderSequence = new AtomicLong(0);
    private final Map<Long, GridStrategyRecord> strategies = new ConcurrentHashMap<>();
    private final Map<Long, List<GridLevel>> strategyLevels = new ConcurrentHashMap<>();
    private final Map<String, String> levelClientOrderIds = new ConcurrentHashMap<>();
    private final AtomicBoolean reconciling = new AtomicBoolean(false);

    public GridStrategyService(OrderService orderService, OrderQueryService orderQueries) {
        this(orderService, orderQueries, null, null, null, null);
    }

    public GridStrategyService(
            OrderService orderService,
            OrderQueryService orderQueries,
            OrderAeronGateway orderAeronGateway) {
        this(orderService, orderQueries, orderAeronGateway, null, null, null);
    }

    @Autowired
    public GridStrategyService(
            OrderService orderService,
            OrderQueryService orderQueries,
            @Autowired(required = false) OrderAeronGateway orderAeronGateway,
            @Autowired(required = false) StringRedisTemplate redis,
            @Autowired(required = false) ObjectMapper objectMapper,
            @Autowired(required = false) TradingOrderProperties orderProperties) {
        this.orderService = orderService;
        this.orderQueries = orderQueries;
        this.orderAeronGateway = orderAeronGateway;
        this.redis = redis;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.orderProperties = orderProperties;
    }

    private String redisKey() {
        String product =
                orderProperties != null && orderProperties.getProductLine() != null
                        ? orderProperties.getProductLine().name()
                        : "DEFAULT";
        return "surprising:grid:" + product + ":strategies";
    }

    @PostConstruct
    void hydrateFromValkey() {
        if (redis == null) {
            return;
        }
        try {
            Map<Object, Object> entries = redis.opsForHash().entries(redisKey());
            if (entries == null || entries.isEmpty()) {
                return;
            }
            int restored = 0;
            for (Map.Entry<Object, Object> entry : entries.entrySet()) {
                if (entry.getValue() == null) continue;
                try {
                    StoredGridStrategy stored =
                            objectMapper.readValue(
                                    String.valueOf(entry.getValue()), StoredGridStrategy.class);
                    if (stored == null || stored.record() == null) continue;
                    long sid = stored.record().strategyId();
                    strategies.put(sid, stored.record());
                    strategyLevels.put(
                            sid,
                            new CopyOnWriteArrayList<>(
                                    stored.levels() == null ? List.of() : stored.levels()));
                    if (stored.levelClientOrderIds() != null) {
                        for (Map.Entry<Integer, String> cid : stored.levelClientOrderIds().entrySet()) {
                            if (cid.getKey() != null && cid.getValue() != null) {
                                levelClientOrderIds.put(levelKey(sid, cid.getKey()), cid.getValue());
                            }
                        }
                    }
                    restored++;
                } catch (Exception ex) {
                    log.warn("Failed to deserialize persisted grid {}: {}", entry.getKey(), ex.getMessage());
                }
            }
            if (restored > 0) {
                log.info("Restored {} grid strategies from Valkey ({})", restored, redisKey());
            }
        } catch (Exception ex) {
            log.warn("Failed to hydrate grid strategies from Valkey: {}", ex.getMessage());
        }
    }

    private void persistStrategy(long strategyId) {
        if (redis == null) {
            return;
        }
        GridStrategyRecord record = strategies.get(strategyId);
        if (record == null) {
            return;
        }
        try {
            List<GridLevel> levels = List.copyOf(strategyLevels.getOrDefault(strategyId, List.of()));
            Map<Integer, String> cids = new HashMap<>();
            for (GridLevel lv : levels) {
                String cid = levelClientOrderIds.get(levelKey(strategyId, lv.levelIndex()));
                if (cid != null) {
                    cids.put(lv.levelIndex(), cid);
                }
            }
            StoredGridStrategy stored = new StoredGridStrategy(record, levels, cids);
            redis.opsForHash()
                    .put(redisKey(), Long.toString(strategyId), objectMapper.writeValueAsString(stored));
        } catch (Exception ex) {
            log.warn("Failed to persist grid strategy {} to Valkey: {}", strategyId, ex.getMessage());
        }
    }

    private void removePersistedStrategy(long strategyId) {
        if (redis == null) {
            return;
        }
        try {
            redis.opsForHash().delete(redisKey(), Long.toString(strategyId));
        } catch (Exception ex) {
            log.warn("Failed to delete grid strategy {} from Valkey: {}", strategyId, ex.getMessage());
        }
    }

    private static boolean isLiveStatus(String status) {
        return STATUS_ACTIVE.equalsIgnoreCase(status)
                || STATUS_RUNNING.equalsIgnoreCase(status)
                || STATUS_PAUSED.equalsIgnoreCase(status);
    }

    /** 创建前校验配额以及与现有保证金/持仓模式的冲突。 */
    private void validateGridCreationGuards(long userId, CreateGridStrategyRequest request) {
        long userLiveCount =
                strategies.values().stream()
                        .filter(s -> s.userId() == userId && isLiveStatus(s.status()))
                        .count();
        Guards.rejectIf(
                userLiveCount >= MAX_LIVE_STRATEGIES_PER_USER,
                () ->
                        "at most "
                                + MAX_LIVE_STRATEGIES_PER_USER
                                + " active or paused grid strategies are allowed per user");
        long instrumentLiveCount =
                strategies.values().stream()
                        .filter(
                                s ->
                                        s.userId() == userId
                                                && s.instrumentId()
                                                        .equalsIgnoreCase(request.instrumentId())
                                                && isLiveStatus(s.status()))
                        .count();
        Guards.rejectIf(
                instrumentLiveCount >= MAX_LIVE_STRATEGIES_PER_INSTRUMENT,
                () ->
                        "at most "
                                + MAX_LIVE_STRATEGIES_PER_INSTRUMENT
                                + " active or paused grid strategies are allowed per instrument");
        if (orderAeronGateway != null) {
            CoreUserStateView state = orderAeronGateway.userState(userId);
            if (state != null) {
                if (state.positionMode() == CorePositionMode.HEDGE) {
                    throw new IllegalArgumentException(
                            "grid bot requires ONE_WAY position mode; switch from HEDGE mode"
                                    + " first");
                }
                for (CorePositionView pos : state.positions()) {
                    if (pos.instrumentId().equalsIgnoreCase(request.instrumentId())
                            && pos.signedQuantitySteps() != 0
                            && pos.marginMode() == CoreMarginMode.ISOLATED) {
                        throw new IllegalArgumentException(
                                "grid bot uses CROSS margin; close or switch your ISOLATED position"
                                        + " on this instrument first");
                    }
                }
            }
            var existingOpen = orderAeronGateway.openOrders(userId, "", 0L, 21);
            int openCount = existingOpen == null ? 0 : existingOpen.size();
            if (openCount + request.gridCount() > 20) {
                throw new IllegalArgumentException(
                        "OPEN_ORDER_LIMIT_EXCEEDED: current open orders ("
                                + openCount
                                + ") plus grid count ("
                                + request.gridCount()
                                + ") exceeds the maximum 20 open orders per product line");
            }
        }
    }

    /** 创建并启动网格交易策略。 */
    public GridStrategyRecord createAndStartGrid(
            long userId, CreateGridStrategyRequest request, long currentPriceTicks) {
        Guards.rejectIf(userId <= 0, "userId must be positive");
        Guards.requireNonNull(request, "request is required");
        Guards.rejectIf(
                request.lowerPriceTicks() <= 0
                        || request.upperPriceTicks() <= request.lowerPriceTicks(),
                "upperPriceTicks must be greater than lowerPriceTicks");
        Guards.rejectIf(
                request.gridCount() < 2 || request.gridCount() > 150,
                "gridCount must be between 2 and 150");
        validateGridCreationGuards(userId, request);
        if (currentPriceTicks <= 0) {
            currentPriceTicks = (request.lowerPriceTicks() + request.upperPriceTicks()) / 2;
        }
        long strategyId = strategyIdGenerator.incrementAndGet();
        ProductLine productLine =
                request.productLine() != null
                        ? request.productLine()
                        : ProductLine.LINEAR_PERPETUAL;
        // 生成各档位价格
        List<Long> priceGrid =
                generatePriceGrid(
                        request.lowerPriceTicks(),
                        request.upperPriceTicks(),
                        request.gridCount(),
                        request.isArithmetic());
        long perGridInvestment = Math.max(1L, request.totalInvestmentUnits() / request.gridCount());
        List<GridLevel> levels = new CopyOnWriteArrayList<>();
        for (int i = 0; i < priceGrid.size(); i++) {
            long price = priceGrid.get(i);
            long qty = Math.max(1L, perGridInvestment / Math.max(1L, price));
            OrderSide side = price < currentPriceTicks ? OrderSide.BUY : OrderSide.SELL;
            String clientOrderId =
                    "grid-"
                            + strategyId
                            + "-"
                            + i
                            + "-"
                            + orderSequence.incrementAndGet();
            levelClientOrderIds.put(levelKey(strategyId, i), clientOrderId);
            long orderId = 0L;
            String status = "PENDING";
            try {
                PlaceOrderRequest orderRequest =
                        new PlaceOrderRequest(
                                userId,
                                clientOrderId,
                                request.instrumentId(),
                                side,
                                OrderType.LIMIT,
                                TimeInForce.GTC,
                                price,
                                qty,
                                MarginMode.CROSS,
                                PositionSide.NET,
                                false,
                                false // GTC 限价挂单，避免盘口微幅波动或 postOnly 关闭时导致网格缺口
                                );
                OrderResponse response = orderService.place(orderRequest);
                if (response != null && response.orderId() > 0) {
                    orderId = response.orderId();
                    status = STATUS_PLACED;
                }
            } catch (Exception ex) {
                log.warn(
                        "Failed to place initial grid level order at price {}: {}",
                        price,
                        ex.getMessage());
            }
            levels.add(new GridLevel(i, price, side.name(), qty, orderId, status));
        }
        GridStrategyRecord record =
                new GridStrategyRecord(
                        strategyId,
                        userId,
                        request.instrumentId(),
                        productLine,
                        request.lowerPriceTicks(),
                        request.upperPriceTicks(),
                        request.gridCount(),
                        request.isArithmetic(),
                        request.totalInvestmentUnits(),
                        STATUS_ACTIVE,
                        0L,
                        0,
                        Instant.now());
        strategies.put(strategyId, record);
        strategyLevels.put(strategyId, levels);
        persistStrategy(strategyId);
        log.info(
                "Grid strategy started: strategyId={}, userId={}, instrumentId={}, grids={}",
                strategyId,
                userId,
                request.instrumentId(),
                request.gridCount());
        return record;
    }

    /** 查询指定用户的网格策略列表（按创建时间倒序）。 */
    public List<GridStrategyRecord> listStrategies(long userId) {
        return strategies.values().stream()
                .filter(s -> s.userId() == userId)
                .sorted(
                        Comparator.comparing(GridStrategyRecord::createdAt)
                                .reversed()
                                .thenComparing(
                                        Comparator.comparingLong(GridStrategyRecord::strategyId)
                                                .reversed()))
                .toList();
    }

    /** 后台全局检索网格策略机器人（可按合约/交易对、状态和用户过滤）。 */
    public List<GridStrategyRecord> listAllStrategies(
            String symbolOrInstrumentId, String status, Long userId) {
        String needle =
                Guards.isBlank(symbolOrInstrumentId)
                        ? null
                        : symbolOrInstrumentId.trim().toUpperCase(Locale.ROOT);
        String expectedStatus =
                Guards.isBlank(status) ? null : status.trim().toUpperCase(Locale.ROOT);
        return strategies.values().stream()
                .filter(s -> userId == null || s.userId() == userId)
                .filter(s ->
                        needle == null
                                || s.instrumentId().toUpperCase(Locale.ROOT).contains(needle))
                .filter(s -> {
                    if (expectedStatus == null) return true;
                    String actual =
                            "ACTIVE".equalsIgnoreCase(s.status())
                                    ? "RUNNING"
                                    : s.status().toUpperCase(Locale.ROOT);
                    return actual.equals(expectedStatus)
                            || s.status().equalsIgnoreCase(expectedStatus);
                })
                .sorted(
                        Comparator.comparing(GridStrategyRecord::createdAt)
                                .reversed()
                                .thenComparing(
                                        Comparator.comparingLong(GridStrategyRecord::strategyId)
                                                .reversed()))
                .toList();
    }

    /** 管理员紧急强制终止任意用户的网格机器人并撤销活动挂单。 */
    public GridStrategyRecord adminStopGrid(long strategyId) {
        GridStrategyRecord record = strategies.get(strategyId);
        Guards.requireNonNull(record, "Grid strategy not found: " + strategyId);
        return stopGrid(record.userId(), strategyId);
    }

    /** 停止网格并撤销所有活动挂单。 */
    public GridStrategyRecord stopGrid(long userId, long strategyId) {
        GridStrategyRecord record = strategies.get(strategyId);
        Guards.rejectIf(record == null || record.userId() != userId, "Grid strategy not found");
        cancelPlacedLevels(userId, strategyLevels.get(strategyId));
        GridStrategyRecord stopped = withStatus(record, STATUS_STOPPED);
        strategies.put(strategyId, stopped);
        persistStrategy(strategyId);
        log.info("Grid strategy stopped: strategyId={}, userId={}", strategyId, userId);
        return stopped;
    }

    /** 暂停网格：撤销未成交活动挂单，保留策略配置与累计收益，暂停期间不再自动补单。 */
    public GridStrategyRecord pauseGrid(long userId, long strategyId) {
        GridStrategyRecord record = strategies.get(strategyId);
        Guards.rejectIf(record == null || record.userId() != userId, "Grid strategy not found");
        Guards.rejectStateIf(
                STATUS_STOPPED.equalsIgnoreCase(record.status()),
                "Stopped grid strategy cannot be paused");
        if (STATUS_PAUSED.equalsIgnoreCase(record.status())) {
            return record;
        }
        cancelPlacedLevels(userId, strategyLevels.get(strategyId));
        GridStrategyRecord paused = withStatus(record, STATUS_PAUSED);
        strategies.put(strategyId, paused);
        persistStrategy(strategyId);
        log.info("Grid strategy paused: strategyId={}, userId={}", strategyId, userId);
        return paused;
    }

    /** 恢复已暂停的网格策略：按当前市价重新布网挂单并恢复自动巡检。 */
    public GridStrategyRecord resumeGrid(long userId, long strategyId, long currentPriceTicks) {
        GridStrategyRecord record = strategies.get(strategyId);
        Guards.rejectIf(record == null || record.userId() != userId, "Grid strategy not found");
        Guards.rejectStateIf(
                !STATUS_PAUSED.equalsIgnoreCase(record.status()),
                "Only paused grid strategies can be resumed");
        long refPrice =
                currentPriceTicks > 0
                        ? currentPriceTicks
                        : (record.lowerPriceTicks() + record.upperPriceTicks()) / 2;
        List<GridLevel> levels = strategyLevels.get(strategyId);
        if (levels != null) {
            for (int i = 0; i < levels.size(); i++) {
                GridLevel lv = levels.get(i);
                if (STATUS_PLACED.equalsIgnoreCase(lv.status())) {
                    continue;
                }
                OrderSide side = lv.priceTicks() < refPrice ? OrderSide.BUY : OrderSide.SELL;
                String clientOrderId =
                        "grid-" + strategyId + "-" + i + "-" + orderSequence.incrementAndGet();
                levelClientOrderIds.put(levelKey(strategyId, i), clientOrderId);
                long orderId = 0L;
                String status = "PENDING";
                try {
                    OrderResponse response =
                            orderService.place(
                                    new PlaceOrderRequest(
                                            userId,
                                            clientOrderId,
                                            record.instrumentId(),
                                            side,
                                            OrderType.LIMIT,
                                            TimeInForce.GTC,
                                            lv.priceTicks(),
                                            lv.quantitySteps(),
                                            MarginMode.CROSS,
                                            PositionSide.NET,
                                            false,
                                            false));
                    if (response != null && response.orderId() > 0) {
                        orderId = response.orderId();
                        status = STATUS_PLACED;
                    }
                } catch (Exception ex) {
                    log.warn(
                            "Failed to resume grid level strategyId={} level={}: {}",
                            strategyId,
                            i,
                            ex.getMessage());
                }
                levels.set(
                        i,
                        new GridLevel(
                                lv.levelIndex(),
                                lv.priceTicks(),
                                side.name(),
                                lv.quantitySteps(),
                                orderId,
                                status));
            }
        }
        GridStrategyRecord resumed = withStatus(record, STATUS_ACTIVE);
        strategies.put(strategyId, resumed);
        persistStrategy(strategyId);
        log.info("Grid strategy resumed: strategyId={}, userId={}", strategyId, userId);
        return resumed;
    }

    /** 删除已停止的历史网格策略并释放内存。 */
    public void deleteGrid(long userId, long strategyId) {
        GridStrategyRecord record = strategies.get(strategyId);
        Guards.rejectIf(record == null || record.userId() != userId, "Grid strategy not found");
        Guards.rejectStateIf(
                !STATUS_STOPPED.equalsIgnoreCase(record.status()),
                "Stop the grid strategy before deleting it");
        strategies.remove(strategyId);
        List<GridLevel> removedLevels = strategyLevels.remove(strategyId);
        if (removedLevels != null) {
            for (GridLevel lv : removedLevels) {
                levelClientOrderIds.remove(levelKey(strategyId, lv.levelIndex()));
            }
        }
        removePersistedStrategy(strategyId);
        log.info("Grid strategy deleted: strategyId={}, userId={}", strategyId, userId);
    }

    private void cancelPlacedLevels(long userId, List<GridLevel> levels) {
        if (levels == null) {
            return;
        }
        for (int i = 0; i < levels.size(); i++) {
            GridLevel level = levels.get(i);
            if (level.orderId() > 0 && STATUS_PLACED.equalsIgnoreCase(level.status())) {
                try {
                    orderService.cancel(new CancelOrderRequest(userId, level.orderId()));
                } catch (Exception ex) {
                    log.debug("Cancel grid order error: {}", ex.getMessage());
                }
                levels.set(
                        i,
                        new GridLevel(
                                level.levelIndex(),
                                level.priceTicks(),
                                level.side(),
                                level.quantitySteps(),
                                level.orderId(),
                                STATUS_CANCELED));
            }
        }
    }

    private static GridStrategyRecord withStatus(GridStrategyRecord record, String status) {
        return new GridStrategyRecord(
                record.strategyId(),
                record.userId(),
                record.instrumentId(),
                record.productLine(),
                record.lowerPriceTicks(),
                record.upperPriceTicks(),
                record.gridCount(),
                record.isArithmetic(),
                record.totalInvestmentUnits(),
                status,
                record.totalProfitUnits(),
                record.matchedTradeCount(),
                record.createdAt());
    }

    /** 查询单个网格策略及各档位挂单详情。 */
    public GridStrategyDetailResponse getDetail(long userId, long strategyId) {
        GridStrategyRecord record = strategies.get(strategyId);
        Guards.rejectIf(record == null || record.userId() != userId, "Grid strategy not found");
        List<GridLevel> levels = strategyLevels.getOrDefault(strategyId, List.of());
        return new GridStrategyDetailResponse(record, List.copyOf(levels));
    }

    /** 定时巡检运行中的网格策略：检测已成交挂单并自动在相邻档位补挂反向单。 */
    @Scheduled(fixedDelay = 5000)
    public void reconcileActiveGrids() {
        if (!reconciling.compareAndSet(false, true)) {
            return;
        }
        try {
            for (GridStrategyRecord record : strategies.values()) {
                if (!STATUS_ACTIVE.equalsIgnoreCase(record.status())
                        && !STATUS_RUNNING.equalsIgnoreCase(record.status())) {
                    continue;
                }
                try {
                    reconcileStrategy(record.strategyId());
                } catch (Exception ex) {
                    log.error(
                            "Grid strategy reconcile failed strategyId={} userId={}: {}",
                            record.strategyId(),
                            record.userId(),
                            ex.getMessage(),
                            ex);
                }
            }
        } finally {
            reconciling.set(false);
        }
    }

    void reconcileStrategy(long strategyId) {
        GridStrategyRecord record = strategies.get(strategyId);
        List<GridLevel> levels = strategyLevels.get(strategyId);
        if (record == null || Guards.isEmpty(levels)) {
            return;
        }
        // 批量快照该用户此合约的活跃挂单 ID，仍在盘口上的档位 O(1) 跳过，避免每格逐个 RPC/DB 查询（N+1）
        Set<Long> activeOpenOrderIds = fetchOpenOrderIds(record.userId(), record.instrumentId());
        int matchedDelta = 0;
        long profitDelta = 0L;
        List<Integer> newlyFilled = new ArrayList<>();
        // Pass 1: 同步各档位挂单最新终态，避免相邻档位因遍历顺序错过补单时机
        for (int i = 0; i < levels.size(); i++) {
            GridLevel level = levels.get(i);
            if (!STATUS_PLACED.equalsIgnoreCase(level.status())) {
                continue;
            }
            if (activeOpenOrderIds != null && activeOpenOrderIds.contains(level.orderId())) {
                continue;
            }
            OrderResponse order = queryLevelOrder(record.userId(), strategyId, i);
            if (order == null) {
                continue;
            }
            if (order.status() == OrderStatus.FILLED) {
                levels.set(
                        i,
                        new GridLevel(
                                level.levelIndex(),
                                level.priceTicks(),
                                level.side(),
                                level.quantitySteps(),
                                level.orderId(),
                                STATUS_FILLED));
                matchedDelta++;
                newlyFilled.add(i);
                if (OrderSide.SELL.name().equalsIgnoreCase(level.side()) && i > 0) {
                    long spread = Math.max(0L, level.priceTicks() - levels.get(i - 1).priceTicks());
                    profitDelta += spread * level.quantitySteps();
                }
            } else if (order.status() == OrderStatus.CANCELED
                    || order.status() == OrderStatus.REJECTED) {
                levels.set(
                        i,
                        new GridLevel(
                                level.levelIndex(),
                                level.priceTicks(),
                                level.side(),
                                level.quantitySteps(),
                                level.orderId(),
                                order.status().name()));
            }
        }
        // Pass 2: 为本轮新成交的档位在相邻格补挂反向单
        for (int i : newlyFilled) {
            placeCounterGridOrder(record, levels, i);
        }
        if (matchedDelta > 0 || profitDelta > 0) {
            strategies.put(
                    strategyId,
                    new GridStrategyRecord(
                            record.strategyId(),
                            record.userId(),
                            record.instrumentId(),
                            record.productLine(),
                            record.lowerPriceTicks(),
                            record.upperPriceTicks(),
                            record.gridCount(),
                            record.isArithmetic(),
                            record.totalInvestmentUnits(),
                            record.status(),
                            record.totalProfitUnits() + profitDelta,
                            record.matchedTradeCount() + matchedDelta,
                            record.createdAt()));
            persistStrategy(strategyId);
        }
    }

    private Set<Long> fetchOpenOrderIds(long userId, String instrumentId) {
        if (orderAeronGateway == null) {
            return null;
        }
        try {
            var openOrders = orderAeronGateway.openOrders(userId, instrumentId, 0L, 1000);
            if (openOrders == null) {
                return null;
            }
            Set<Long> ids = new HashSet<>(openOrders.size());
            for (var open : openOrders) {
                if (open != null) {
                    ids.add(open.orderId());
                }
            }
            return ids;
        } catch (Exception ex) {
            return null;
        }
    }

    private OrderResponse queryLevelOrder(long userId, long strategyId, int levelIndex) {
        String clientOrderId = levelClientOrderIds.get(levelKey(strategyId, levelIndex));
        if (clientOrderId == null) {
            return null;
        }
        try {
            return orderQueries.getByClientOrderId(userId, clientOrderId, null);
        } catch (Exception ex) {
            return null;
        }
    }

    private void placeCounterGridOrder(
            GridStrategyRecord record, List<GridLevel> levels, int filledIndex) {
        GridLevel level = levels.get(filledIndex);
        boolean filledBuy = OrderSide.BUY.name().equalsIgnoreCase(level.side());
        int counterIdx = filledBuy ? filledIndex + 1 : filledIndex - 1;
        if (counterIdx < 0 || counterIdx >= levels.size()) {
            return;
        }
        GridLevel target = levels.get(counterIdx);
        if (STATUS_PLACED.equalsIgnoreCase(target.status())) {
            return;
        }
        OrderSide counterSide = filledBuy ? OrderSide.SELL : OrderSide.BUY;
        String nextClientId =
                "grid-"
                        + record.strategyId()
                        + "-"
                        + counterIdx
                        + "-"
                        + orderSequence.incrementAndGet();
        levelClientOrderIds.put(levelKey(record.strategyId(), counterIdx), nextClientId);
        try {
            OrderResponse placed =
                    orderService.place(
                            new PlaceOrderRequest(
                                    record.userId(),
                                    nextClientId,
                                    record.instrumentId(),
                                    counterSide,
                                    OrderType.LIMIT,
                                    TimeInForce.GTC,
                                    target.priceTicks(),
                                    target.quantitySteps(),
                                    MarginMode.CROSS,
                                    PositionSide.NET,
                                    false,
                                    false));
            if (placed != null && placed.orderId() > 0) {
                levels.set(
                        counterIdx,
                        new GridLevel(
                                target.levelIndex(),
                                target.priceTicks(),
                                counterSide.name(),
                                target.quantitySteps(),
                                placed.orderId(),
                                STATUS_PLACED));
            }
        } catch (Exception ex) {
            log.warn(
                    "Failed to place counter grid order strategyId={} level={}: {}",
                    record.strategyId(),
                    counterIdx,
                    ex.getMessage());
        }
    }

    private static String levelKey(long strategyId, int levelIndex) {
        return strategyId + ":" + levelIndex;
    }

    public List<Long> generatePriceGrid(long lower, long upper, int count, boolean isArithmetic) {
        List<Long> grid = new ArrayList<>(count);
        if (isArithmetic) {
            long step = Math.max(1L, (upper - lower) / count);
            for (int i = 0; i < count; i++) {
                grid.add(lower + i * step);
            }
        } else {
            double ratio = Math.pow((double) upper / (double) lower, 1.0 / count);
            for (int i = 0; i < count; i++) {
                long price = Math.round(lower * Math.pow(ratio, i));
                grid.add(price);
            }
        }
        return grid;
    }
}
