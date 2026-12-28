package com.surprising.trading.order.service;

import com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide;
import com.surprising.product.api.ProductLine;
import com.surprising.product.api.utils.InstrumentIds;
import com.surprising.trading.api.model.PlaceOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.matching.service.MatchingMarketDataService;
import java.util.Comparator;

/** 订单下单、改单与撤单请求的纯参数校验及标准化。 */
final class OrderRequestNormalizer {
    private OrderRequestNormalizer() {}

    static void requireBatchSize(int size, int max, String field) {
        Guards.rejectIf(size < 1 || size > max, field + " size must be in [1, " + max + "]");
    }

    static void validateCancelRequest(CancelOrderRequest request) {
        Guards.rejectIf(
                request == null || request.userId() <= 0L || request.orderId() <= 0L,
                "userId and orderId must be positive");
    }

    static PlaceOrderRequest normalize(
            PlaceOrderRequest request,
            ProductLine currentProductLine,
            MatchingMarketDataService bboOrderBook) {
        Guards.requireNonNull(request, "order request is required");
        Guards.rejectIf(request.userId() <= 0, "userId must be positive");
        if (request.side() == null
                || request.orderType() == null
                || request.timeInForce() == null) {
            throw new IllegalArgumentException("side, orderType and timeInForce are required");
        }
        Guards.rejectIf(
                request.priceTicks() < 0 || request.quantitySteps() <= 0,
                "priceTicks must be non-negative and quantitySteps must be positive");
        String clientOrderId = normalizeClientOrderId(request.clientOrderId());
        String instrumentId = normalizeInstrumentId(request.instrumentId());
        OrderType resolvedOrderType = request.orderType();
        TimeInForce resolvedTif = request.timeInForce();
        long priceTicks = resolveLimitPrice(request, instrumentId, bboOrderBook);
        if (resolvedOrderType == OrderType.MARKET_TO_LIMIT) {
            priceTicks = resolveOppositeBestPrice(request.side(), instrumentId, bboOrderBook);
            resolvedOrderType = OrderType.LIMIT;
            if (resolvedTif == TimeInForce.IOC || resolvedTif == TimeInForce.FOK) {
                resolvedTif = TimeInForce.GTC;
            }
        } else if (resolvedOrderType == OrderType.PEGGED) {
            PegPriceType peg =
                    request.pegPriceType() == null ? PegPriceType.PRIMARY : request.pegPriceType();
            priceTicks = resolvePeggedPrice(request.side(), peg, instrumentId, bboOrderBook);
            resolvedOrderType = OrderType.LIMIT;
        }
        Long resolvedExpireMs = resolveExpirationEpochMs(resolvedTif, request.expireTimeEpochMs());
        if (resolvedTif == TimeInForce.GTD || resolvedTif == TimeInForce.DAY) {
            resolvedTif = TimeInForce.GTC;
        }
        PositionSide positionSide = PositionSide.defaultIfNull(request.positionSide());
        Guards.rejectIf(
                currentProductLine == ProductLine.SPOT && positionSide.isHedgeSide(),
                "现货订单不支持 LONG/SHORT 仓位方向");
        MarginMode marginMode = MarginMode.defaultIfNull(request.marginMode());
        boolean reduceOnly =
                request.reduceOnly()
                        || positionSide.isHedgeSide() && positionSide.isClosingSide(request.side());
        if (request.bboPriceMode() == null
                && resolvedOrderType == request.orderType()
                && resolvedTif == request.timeInForce()
                && java.util.Objects.equals(resolvedExpireMs, request.expireTimeEpochMs())
                && clientOrderId.equals(request.clientOrderId())
                && instrumentId.equals(request.instrumentId())
                && priceTicks == request.priceTicks()
                && marginMode == request.marginMode()
                && positionSide == request.positionSide()
                && reduceOnly == request.reduceOnly()) {
            return request;
        }
        return new PlaceOrderRequest(
                request.userId(),
                clientOrderId,
                instrumentId,
                request.side(),
                resolvedOrderType,
                resolvedTif,
                priceTicks,
                request.quantitySteps(),
                marginMode,
                positionSide,
                reduceOnly,
                request.postOnly(),
                null,
                request.takeProfitPriceTicks(),
                request.stopLossPriceTicks(),
                request.tpSlPriceSource(),
                request.stpMode(),
                resolvedExpireMs,
                request.pegPriceType());
    }

    private static long resolveLimitPrice(
            PlaceOrderRequest request,
            String instrumentId,
            MatchingMarketDataService bboOrderBook) {
        var mode = request.bboPriceMode();
        if (mode == null) {
            return request.priceTicks();
        }
        Guards.rejectIf(
                request.orderType() != OrderType.LIMIT || request.priceTicks() != 0,
                "BBO requires a LIMIT order with priceTicks=0");
        Guards.rejectStateIf(bboOrderBook == null, "BBO order book is unavailable");
        boolean buyBook = (request.side() == OrderSide.BUY) == mode.sameSide();
        var bookSide = buyBook ? CoreOrderSide.BUY : CoreOrderSide.SELL;
        var book = bboOrderBook.orderBookSnapshot(instrumentId, mode.depth());
        var prices =
                (buyBook ? book.bids() : book.asks())
                        .stream()
                                .filter(level ->
                                        level.quantitySteps() > 0 && level.priceTicks() > 0)
                                .map(OrderBookLevel::priceTicks)
                                .distinct()
                                .sorted(
                                        buyBook
                                                ? Comparator.reverseOrder()
                                                : Comparator.naturalOrder())
                                .toList();
        if (prices.size() < mode.depth()) {
            throw new IllegalArgumentException(
                    "BBO_DEPTH_UNAVAILABLE: requested "
                            + mode.depth()
                            + " levels on "
                            + bookSide
                            + ", available "
                            + prices.size());
        }
        return prices.get(mode.depth() - 1);
    }

    private static long resolveOppositeBestPrice(
            OrderSide side, String instrumentId, MatchingMarketDataService orderBook) {
        Guards.rejectStateIf(orderBook == null, "MARKET_TO_LIMIT requires live order book");
        var book = orderBook.orderBookSnapshot(instrumentId, 1);
        var levels = side == OrderSide.BUY ? book.asks() : book.bids();
        return levels.stream()
                .filter(l -> l.quantitySteps() > 0 && l.priceTicks() > 0)
                .map(OrderBookLevel::priceTicks)
                .sorted(side == OrderSide.BUY ? Comparator.naturalOrder() : Comparator.reverseOrder())
                .findFirst()
                .orElseThrow(
                        () ->
                                new IllegalArgumentException(
                                        "MARKET_TO_LIMIT_NO_LIQUIDITY: empty opposite book"));
    }

    private static long resolvePeggedPrice(
            OrderSide side,
            PegPriceType pegType,
            String instrumentId,
            MatchingMarketDataService orderBook) {
        Guards.rejectStateIf(orderBook == null, "PEGGED order requires live order book");
        var book = orderBook.orderBookSnapshot(instrumentId, 1);
        Long bestBid =
                book.bids().stream()
                        .filter(l -> l.quantitySteps() > 0 && l.priceTicks() > 0)
                        .map(OrderBookLevel::priceTicks)
                        .max(Comparator.naturalOrder())
                        .orElse(null);
        Long bestAsk =
                book.asks().stream()
                        .filter(l -> l.quantitySteps() > 0 && l.priceTicks() > 0)
                        .map(OrderBookLevel::priceTicks)
                        .min(Comparator.naturalOrder())
                        .orElse(null);
        return switch (pegType) {
            case PRIMARY -> {
                Long target = side == OrderSide.BUY ? bestBid : bestAsk;
                Guards.rejectIf(target == null, "PEGGED_PRIMARY_UNAVAILABLE: empty same-side book");
                yield target;
            }
            case MIDPOINT, LAST_TRADE -> {
                if (bestBid != null && bestAsk != null) {
                    yield Math.max(1L, Math.addExact(bestBid, bestAsk) / 2L);
                }
                Long fallback = bestBid != null ? bestBid : bestAsk;
                Guards.rejectIf(fallback == null, "PEGGED_PRICE_UNAVAILABLE: empty order book");
                yield fallback;
            }
        };
    }

    static Long resolveExpirationEpochMs(TimeInForce tif, Long requestedExpireMs) {
        if (tif == TimeInForce.GTD) {
            long now = System.currentTimeMillis();
            Guards.rejectIf(
                    requestedExpireMs == null || requestedExpireMs <= now,
                    "GTD order requires expireTimeEpochMs in the future");
            return requestedExpireMs;
        }
        if (tif == TimeInForce.DAY) {
            return java.time.LocalDate.now(java.time.ZoneOffset.UTC)
                            .plusDays(1)
                            .atStartOfDay(java.time.ZoneOffset.UTC)
                            .toInstant()
                            .toEpochMilli()
                    - 1L;
        }
        return requestedExpireMs;
    }

    static AmendOrderRequest normalizeAmend(AmendOrderRequest request) {
        Guards.requireNonNull(request, "amend order request is required");
        Guards.rejectIf(
                request.userId() <= 0 || request.orderId() <= 0,
                "userId and orderId must be positive");
        String newClientOrderId = normalizeClientOrderId(request.newClientOrderId());
        Guards.rejectIf(
                request.priceTicks() != null && request.priceTicks() <= 0,
                "priceTicks must be positive for amend");
        Guards.rejectIf(
                request.quantitySteps() != null && request.quantitySteps() <= 0,
                "quantitySteps must be positive for amend");
        if (request.priceTicks() == null
                && request.quantitySteps() == null
                && request.timeInForce() == null
                && request.postOnly() == null) {
            throw new IllegalArgumentException(
                    "amend request must change price, quantity, timeInForce or postOnly");
        }
        Guards.rejectIf(
                request.timeInForce() == TimeInForce.IOC
                        || request.timeInForce() == TimeInForce.FOK,
                "amended resting order requires GTC or GTX");
        return new AmendOrderRequest(
                request.userId(),
                request.orderId(),
                newClientOrderId,
                request.priceTicks(),
                request.quantitySteps(),
                request.timeInForce(),
                request.postOnly(),
                request.clientRequestId());
    }

    static String normalizeInstrumentId(String instrumentId) {
        Guards.requireNonBlank(instrumentId, "instrumentId is required");
        String normalized = instrumentId.trim().toUpperCase();
        Guards.rejectIf(
                !InstrumentIds.valid(normalized), () -> "invalid instrumentId: " + instrumentId);
        return normalized;
    }

    static String normalizeClientOrderId(String clientOrderId) {
        String normalized = emptyToNull(clientOrderId);
        Guards.requireNonNull(normalized, "clientOrderId is required");
        Guards.rejectIf(normalized.length() > 64, "clientOrderId length must be <= 64");
        return normalized;
    }

    static void requireOrderId(long orderId) {
        Guards.rejectIf(orderId <= 0, "orderId must be positive");
    }

    private static String emptyToNull(String value) {
        return Guards.isBlank(value) ? null : value.trim();
    }
}
