package com.surprising.aeron.service.matcher;

import com.surprising.aeron.exception.FatalMatchingDivergenceException;
import com.surprising.aeron.model.CoreOrderState;
import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.matcher.OrderBookSnapshot.BookImage;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import exchange.core2.core.common.*;
import exchange.core2.core.common.config.LoggingConfiguration;
import exchange.core2.core.orderbook.*;
import java.util.*;
import net.openhft.chronicle.bytes.Bytes;

/** 订单簿快照捕获、活动订单对账、状态哈希折叠与 L2 盘口读取协作器。 */
final class OrderBookSnapshotSupport {
    private final OrderBookEngine engine;

    OrderBookSnapshotSupport(OrderBookEngine engine) {
        this.engine = engine;
    }

    OrderBookSnapshot captureSnapshot(
            long snapshotId,
            long coreSequence,
            long businessStateHash,
            TradingCoreState state,
            Iterable<CoreOrderState> activeOrders) {
        engine.requireOwner();
        CoreGuards.rejectIf(
                snapshotId <= 0
                        || coreSequence < 0
                        || businessStateHash == 0
                        || state == null
                        || activeOrders == null,
                "invalid matcher snapshot request");
        reconcileOpenOrders(activeOrders, coreSequence, snapshotId, "matcher snapshot");
        var books = images();
        return new OrderBookSnapshot(
                state.productLine(),
                engine.topology(),
                snapshotId,
                coreSequence,
                engine.nativeSequence,
                engine.matcherEvidence.snapshot(),
                businessStateHash,
                stateHash(books),
                engine.symbols,
                engine.snapshotUsers(),
                books);
    }

    private List<BookImage> images() {
        var images = new ArrayList<BookImage>(engine.books.size());
        var bytes = Bytes.allocateElasticOnHeap();
        try {
            for (int symbolId : engine.books.keySet().toSortedArray()) {
                bytes.clear();
                engine.books.get(symbolId).writeMarshallable(bytes);
                images.add(new BookImage(symbolId, bytes.toByteArray()));
            }
            return images;
        } finally {
            bytes.releaseLast();
        }
    }

    // 原生字节按合约、买卖方向和价格时间优先顺序生成，不依赖 JVM 的枚举对象哈希。
    private static int stateHash(List<BookImage> books) {
        int hash = 1;
        for (var book : books) hash = 31 * hash + book.stateHash();
        return hash;
    }

    void restore(OrderBookSnapshot snapshot) {
        for (var image : snapshot.books()) {
            var bytes = Bytes.wrapForRead(image.data());
            try {
                // 0.6.0 默认订单不含逐单费率与到期时间，固定为九个 long 和一个方向字节。
                byte type = bytes.readByte();
                var spec = new CoreSymbolSpecification(bytes);
                int count = bytes.readInt();
                CoreGuards.rejectIf(
                        type != IOrderBook.OrderBookImplType.DIRECT.getCode()
                                || !spec.equals(OrderBookEngine.specification(image.symbolId()))
                                || count < 0
                                || bytes.readRemaining() != count * (9L * Long.BYTES + 1),
                        "invalid direct order book header");
                bytes.readPosition(0);
                var book =
                        IOrderBook.create(
                                bytes,
                                engine.pool,
                                OrderBookEventsHelper.NON_POOLED_EVENTS_HELPER,
                                LoggingConfiguration.DEFAULT);
                CoreGuards.rejectIf(bytes.readRemaining() != 0, "trailing order book bytes");
                book.validateInternalState();
                engine.books.put(image.symbolId(), book);
            } finally {
                bytes.releaseLast();
            }
        }
    }

    void reconcileOpenOrders(
            Iterable<CoreOrderState> activeOrders,
            long coreSequence,
            long snapshotId,
            String operation) {
        Map<Long, ReconciledOrder> expected = new HashMap<>();
        for (CoreOrderState order : activeOrders) {
            if (order.status() != CoreOrderStatus.OPEN) {
                throw new FatalMatchingDivergenceException(
                        operation,
                        coreSequence,
                        snapshotId,
                        "active-order index contains a terminal order");
            }
            Integer symbolId = engine.symbols.get(order.instrumentId());
            if (symbolId == null) {
                throw new FatalMatchingDivergenceException(
                        operation,
                        coreSequence,
                        snapshotId,
                        "Core open order references an unregistered matcher instrumentId");
            }
            if (expected.put(
                            order.orderId(),
                            new ReconciledOrder(
                                    symbolId,
                                    order.orderId(),
                                    order.userId(),
                                    order.side() == CoreOrderSide.BUY
                                            ? OrderAction.BID
                                            : OrderAction.ASK,
                                    order.matchingPriceTicks(),
                                    order.quantitySteps(),
                                    order.executedQuantitySteps(),
                                    order.matchingPriceTicks()))
                    != null) {
                throw new FatalMatchingDivergenceException(
                        operation,
                        coreSequence,
                        snapshotId,
                        "active-order index contains duplicate order ID " + order.orderId());
            }
        }
        Map<Long, ReconciledOrder> actual = new HashMap<>();
        for (var book : engine.books) {
            int symbolId = book.getSymbolSpec().symbolId;
            java.util.stream.Stream.concat(book.askOrdersStream(true), book.bidOrdersStream(true))
                    .forEach(order -> {
                        if (order.getOrderIdHi() != 0
                                || order.getUidHi() != 0
                                || order.getExpireAt() != 0
                                || order.getOrderTakerFee() != -1
                                || order.getOrderMakerFee() != -1)
                            throw new FatalMatchingDivergenceException(
                                    operation,
                                    coreSequence,
                                    snapshotId,
                                    "unsupported native order fields");
                        var reconciled =
                                new ReconciledOrder(
                                        symbolId,
                                        order.getOrderIdLo(),
                                        order.getUidLo(),
                                        order.getAction(),
                                        order.getPrice(),
                                        order.getSize(),
                                        order.getFilled(),
                                        order.getReserveBidPrice());
                        if (actual.put(order.getOrderIdLo(), reconciled) != null)
                            throw new FatalMatchingDivergenceException(
                                    operation,
                                    coreSequence,
                                    snapshotId,
                                    "exchange-core returned duplicate open order ID "
                                            + order.getOrderIdLo());
                    });
        }
        if (!expected.equals(actual)) {
            throw new FatalMatchingDivergenceException(
                    operation,
                    coreSequence,
                    snapshotId,
                    "Core OPEN orders do not exactly match exchange-core open orders"
                            + " (expected="
                            + expected.size()
                            + ", actual="
                            + actual.size()
                            + ')');
        }
    }

    int currentEngineStateHash() {
        return stateHash(images());
    }

    private List<CoreBookLevelView> levels(String name, int id, int depth) {
        engine.requireOwner();
        var book = engine.books.get(id);
        return book == null ? List.of() : bookLevels(name, book.getL2MarketDataSnapshot(depth));
    }

    List<CoreBookLevelView> orderBookLevels(String requestedSymbol, int depth) {
        CoreGuards.rejectIf(
                CoreGuards.isBlank(requestedSymbol) || depth < 1 || depth > 100,
                "invalid single-instrumentId book query");
        String instrumentId = requestedSymbol.trim().toUpperCase(Locale.ROOT);
        Integer symbolId = engine.symbols.get(instrumentId);
        if (symbolId == null) return List.of();
        return levels(instrumentId, symbolId, depth);
    }

    OrderBookDepthSnapshot orderBookBootstrap(int depth) {
        CoreGuards.rejectIf(depth < 1 || depth > 100, "invalid matcher bootstrap query");
        var entries = new ArrayList<>(engine.symbols.entrySet());
        entries.sort(Map.Entry.comparingByKey());
        ArrayList<CoreBookLevelView> levels = new ArrayList<>();
        List<String> entrySymbols = new ArrayList<>(entries.size());
        for (Map.Entry<String, Integer> entry : entries) {
            entrySymbols.add(entry.getKey());
            levels.addAll(levels(entry.getKey(), entry.getValue(), depth));
        }
        return new OrderBookDepthSnapshot(entrySymbols, levels);
    }

    private static List<CoreBookLevelView> bookLevels(String instrumentId, L2MarketData book) {
        List<CoreBookLevelView> levels = new ArrayList<>(Math.addExact(book.askSize, book.bidSize));
        for (int index = 0; index < book.askSize; index++) {
            levels.add(
                    new CoreBookLevelView(
                            instrumentId,
                            CoreOrderSide.SELL,
                            book.askPrices[index],
                            book.askVolumes[index],
                            book.askOrders[index]));
        }
        for (int index = 0; index < book.bidSize; index++) {
            levels.add(
                    new CoreBookLevelView(
                            instrumentId,
                            CoreOrderSide.BUY,
                            book.bidPrices[index],
                            book.bidVolumes[index],
                            book.bidOrders[index]));
        }
        levels.sort(
                Comparator.comparing(CoreBookLevelView::side)
                        .thenComparingLong(CoreBookLevelView::priceTicks));
        return levels;
    }

    private record ReconciledOrder(
            int symbolId,
            long orderId,
            long userId,
            OrderAction action,
            long price,
            long size,
            long filled,
            long reserveBidPrice) {}
}
