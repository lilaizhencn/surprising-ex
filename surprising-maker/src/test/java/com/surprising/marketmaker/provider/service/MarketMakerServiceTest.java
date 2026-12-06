package com.surprising.marketmaker.provider.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.api.client.InstrumentRpcApi;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.marketmaker.api.model.MakerApiModels.*;
import com.surprising.marketmaker.provider.client.MakerAeronTradingGateway;
import com.surprising.marketmaker.provider.config.MarketMakerProperties;
import com.surprising.marketmaker.provider.model.MakerModels.*;
import com.surprising.marketmaker.provider.model.MarketMakerAdminModels;
import com.surprising.marketmaker.provider.repository.MarketMakerRunEventRepository;
import com.surprising.marketmaker.provider.repository.MarketMakerRunEventRepository.CursorPage;
import com.surprising.marketmaker.provider.repository.MarketMakerRunEventRepository.MarketMakerRunEventRecord;
import com.surprising.marketmaker.provider.repository.MarketMakerRunEventRepository.MarketMakerRunEventWrite;
import com.surprising.marketmaker.provider.store.MarketMakerStrategyOverrideStore;
import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.OrderCommandResult;
import com.surprising.trading.api.model.OrderResponse;
import com.surprising.trading.api.model.PlaceOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class MarketMakerServiceTest {

    private static final ObjectMapper ORDER_OBJECT_MAPPER =
            JsonMapper.builder().findAndAddModules().build();

    @Test
    void excludingOwnQuotesAggregatesSamePriceAndKeepsMixedExternalLiquidity() {
        var fixtures = new Fixtures(List.of());
        var service = fixtures.service();
        var book =
                new OrderBookSnapshotResponse(
                        "1",
                        1,
                        3,
                        List.of(
                                new OrderBookLevel(100, 10, 3),
                                new OrderBookLevel(99, 11, 3),
                                new OrderBookLevel(98, 10, 1)),
                        List.of(new OrderBookLevel(100, 11, 3)),
                        Instant.now());
        var orders =
                List.of(
                        order(1, 900001, "a", OrderSide.BUY, 100, 4, OrderStatus.ACCEPTED),
                        order(2, 900001, "b", OrderSide.BUY, 100, 6, OrderStatus.PENDING_RESERVE),
                        order(3, 900001, "c", OrderSide.BUY, 99, 10, OrderStatus.PARTIALLY_FILLED),
                        order(4, 900001, "d", OrderSide.BUY, 98, 10, OrderStatus.CANCELED),
                        order(5, 900001, "e", OrderSide.SELL, 100, 10, OrderStatus.ACCEPTED));
        OrderBookSnapshotResponse external =
                MakerQuoteMatchingSupport.excludeOwnQuotes(book, orders);
        assertThat(external.bids()).containsExactly(book.bids().get(1), book.bids().get(2));
        assertThat(external.asks()).containsExactlyElementsOf(book.asks());
        assertThat(external.bids().getFirst().quantitySteps())
                .isEqualTo(11); // retain the existing mixed-level semantics
    }

    @Test
    void multipleAccountsReceiveQuotesInOneInstrumentCycle() {
        var fixtures = new Fixtures(List.of());
        fixtures.accountIds = List.of(900001L, 900002L, 900003L);
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.placeRequests)
                .extracting(PlaceOrderRequest::userId)
                .contains(900001L, 900002L, 900003L);
    }

    @Test
    void unavailableUserStateNeverPlacesOrCancelsQuotes() {
        var fixtures = new Fixtures(List.of());
        fixtures.userStateUnavailable = true;
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.placeRequests).isEmpty();
        assertThat(fixtures.orderRpc.cancelRequests).isEmpty();
    }

    @Test
    void disabledEngineDrainsOnlyItsOwnedOrdersWithoutPlacingNewQuotes() {
        var orders = new ArrayList<>(staleOrders(2));
        orders.add(
                order(
                        9999L,
                        900001L,
                        "manual-user-order",
                        OrderSide.BUY,
                        49000L,
                        1L,
                        OrderStatus.ACCEPTED));
        var fixtures = new Fixtures(orders);
        var service = fixtures.service(); // engine is initially disabled
        assertThat(service.runScheduledStrategy("47", ProductLine.LINEAR_PERPETUAL)).isFalse();
        assertThat(fixtures.orderRpc.cancelRequests)
                .extracting(CancelOrderRequest::orderId)
                .containsExactlyInAnyOrder(1000L, 1001L, 2000L, 2001L);
        assertThat(fixtures.orderRpc.placeRequests).isEmpty();
    }

    @Test
    void simulatedOrdersVaryIndividuallyWithoutForcingAlternatingSides() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.tradeBatchSize = 8;
        var service = fixtures.service();
        var strategy = fixtures.properties().getStrategies().getFirst();
        var instrument = new FakeInstrumentRpc(100L).latest(1, ProductLine.LINEAR_PERPETUAL);
        var book = new FakeMarketDataRpc(49_990, 50_010, false).orderBook("1", 50);
        var requests =
                service.simulatedOrders(
                        strategy,
                        "1",
                        900002L,
                        1,
                        instrument,
                        book,
                        null,
                        0,
                        new java.util.Random(42));
        assertThat(requests).hasSize(8);
        assertThat(requests)
                .extracting(PlaceOrderRequest::side)
                .contains(OrderSide.BUY, OrderSide.SELL);
        assertThat(requests.stream().map(PlaceOrderRequest::quantitySteps).distinct().count())
                .isGreaterThan(1);
        assertThat(requests).allSatisfy(r -> assertThat(r.quantitySteps()).isBetween(1L, 10L));
        assertThat(
                        java.util.stream.IntStream.range(1, requests.size())
                                .anyMatch(
                                        i -> requests.get(i).side() == requests.get(i - 1).side()))
                .isTrue();
    }

    @Test
    void simulatedBatchReservesInventoryForAnySubsetOfFills() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.tradeBatchSize = 8;
        var service = fixtures.service();
        var strategy = fixtures.properties().getStrategies().getFirst();
        var instrument = new FakeInstrumentRpc(100L).latest(1, ProductLine.LINEAR_PERPETUAL);
        var book = new FakeMarketDataRpc(49_990, 50_010, false).orderBook("1", 50);
        for (long position : new long[] {4998, -4998, 5000, -5000, 5010, -5010}) {
            var requests =
                    service.simulatedOrders(
                            strategy,
                            "1",
                            900002L,
                            1,
                            instrument,
                            book,
                            null,
                            position,
                            new java.util.Random(42));
            long buys =
                    requests.stream()
                            .filter(r -> r.side() == OrderSide.BUY)
                            .mapToLong(PlaceOrderRequest::quantitySteps)
                            .sum();
            long sells =
                    requests.stream()
                            .filter(r -> r.side() == OrderSide.SELL)
                            .mapToLong(PlaceOrderRequest::quantitySteps)
                            .sum();
            assertThat(buys).isLessThanOrEqualTo(Math.max(0, 5000 - position));
            assertThat(sells).isLessThanOrEqualTo(Math.max(0, 5000 + position));
            if (Math.abs(position) > 5000)
                assertThat(requests)
                        .allSatisfy(r ->
                                assertThat(r.side())
                                        .isEqualTo(position > 0 ? OrderSide.SELL : OrderSide.BUY));
        }
    }

    @Test
    void simulatedOrdersRespectLiquidityAndNeverInventTheMissingSide() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.tradeBatchSize = 8;
        var service = fixtures.service();
        var strategy = fixtures.properties().getStrategies().getFirst();
        var instrument = new FakeInstrumentRpc(100L).latest(1, ProductLine.LINEAR_PERPETUAL);
        var book =
                new OrderBookSnapshotResponse(
                        "1",
                        1,
                        50,
                        List.of(),
                        List.of(new OrderBookLevel(50_010, 3, 1)),
                        Instant.now());
        var requests =
                service.simulatedOrders(
                        strategy,
                        "1",
                        900002L,
                        1,
                        instrument,
                        book,
                        null,
                        0,
                        new java.util.Random(42));
        assertThat(requests)
                .isNotEmpty()
                .allSatisfy(r -> assertThat(r.side()).isEqualTo(OrderSide.BUY));
        assertThat(requests.stream().mapToLong(PlaceOrderRequest::quantitySteps).sum())
                .isLessThanOrEqualTo(3);
    }

    @Test
    void completedCycleDoesNotInventTradesWithoutExternalPrints() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.tradeEnabled = true;
        MarketMakerService service = fixtures.service();
        for (int cycle = 0; cycle < 3; cycle++) {
            service.runOnce(new MarketMakerRunRequest("47", "1"));
        }
        assertThat(
                        fixtures.orderRpc.placeRequests.stream()
                                .filter(request -> request.timeInForce() == TimeInForce.IOC))
                .isEmpty();
        assertThat(fixtures.runEventRepository.events)
                .noneMatch(event ->
                        event.eventType().equals("TRADE_NO_FILL")
                                || event.eventType().equals("TRADE_EXECUTED"));
    }

    @Test
    void successfulBatchWithoutTerminalOrderDetailsIsNotRejectedOrAssumedUnfilled() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.tradeEnabled = true;
        fixtures.tradeBatchSize = 8;
        fixtures.orderRpc.omitMarketBatchDetails = true;
        fixtures.service(fixtures.runEventRepository, tape(8, OrderSide.BUY))
                .runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.runEventRepository.events)
                .filteredOn(event -> event.eventType().equals("TRADE_SUBMITTED"))
                .singleElement()
                .satisfies(event -> {
                    assertThat(event.submittedOrders()).isEqualTo(8L);
                    assertThat(event.rejectedOrders()).isZero();
                    assertThat(event.skippedReason()).isNull();
                });
        assertThat(fixtures.runEventRepository.events)
                .noneMatch(event ->
                        event.eventType().equals("TRADE_REJECTED")
                                || event.eventType().equals("TRADE_NO_FILL")
                                || event.eventType().equals("TRADE_EXECUTED"));
    }

    @Test
    void rejectedSimulatedBatchRetainsCoreReasonAndDoesNotCountFills() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.tradeEnabled = true;
        fixtures.tradeBatchSize = 8;
        fixtures.orderRpc.rejectMarketBatch = true;
        fixtures.service(fixtures.runEventRepository, tape(8, OrderSide.BUY))
                .runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.runEventRepository.events)
                .filteredOn(event -> event.eventType().equals("TRADE_REJECTED"))
                .singleElement()
                .satisfies(event -> {
                    assertThat(event.errorMessage()).isEqualTo("INSUFFICIENT_BALANCE");
                    assertThat(event.rejectedOrders()).isEqualTo(8L);
                    assertThat(event.submittedOrders()).isZero();
                });
        assertThat(fixtures.runEventRepository.events)
                .noneMatch(event -> event.eventType().equals("TRADE_EXECUTED"));
    }

    @Test
    void simulatedUsersSubmitDistinctMarketOrdersThroughCoreBatchApi() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.tradeEnabled = true;
        fixtures.tradeBatchSize = 8;
        fixtures.service(fixtures.runEventRepository, tape(8, OrderSide.BUY))
                .runOnce(new MarketMakerRunRequest("47", "1"));
        var trades =
                fixtures.orderRpc.placeRequests.stream()
                        .filter(r -> r.orderType() == OrderType.MARKET)
                        .toList();
        assertThat(trades).hasSize(8);
        assertThat(trades).extracting(PlaceOrderRequest::clientOrderId).doesNotHaveDuplicates();
        assertThat(trades).allSatisfy(r -> assertThat(r.timeInForce()).isEqualTo(TimeInForce.IOC));
        assertThat(fixtures.runEventRepository.events)
                .noneMatch(e -> e.eventType().equals("TRADE_EXECUTED"));
    }

    @Test
    void rejectedQuotesDegradeTheCycleAndRecoverOnlyAfterSuccessfulReplenishment() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.orderRpc.rejectQuoteBatch = true;
        MarketMakerService service = fixtures.service();

        var rejected = service.runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(rejected.strategies())
                .singleElement()
                .satisfies(strategy -> {
                    assertThat(strategy.status()).isEqualTo(MarketMakerStrategyStatus.DEGRADED);
                    assertThat(strategy.lastError()).contains("INSUFFICIENT_AVAILABLE_BALANCE");
                });
        assertThat(fixtures.orderRpc.openOrders).isEmpty();
        assertThat(fixtures.runEventRepository.events)
                .noneMatch(event -> event.eventType().equals("CYCLE_SUCCESS"));
        assertThat(fixtures.runEventRepository.events)
                .filteredOn(event -> event.eventType().equals("CYCLE_FAILED"))
                .singleElement()
                .satisfies(event -> {
                    assertThat(event.rejectedOrders()).isEqualTo(6);
                    assertThat(event.errorMessage()).contains("INSUFFICIENT_AVAILABLE_BALANCE");
                });

        fixtures.orderRpc.rejectQuoteBatch = false;
        var recovered = service.runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(recovered.strategies())
                .singleElement()
                .satisfies(strategy -> {
                    assertThat(strategy.status()).isEqualTo(MarketMakerStrategyStatus.RUNNING);
                    assertThat(strategy.lastError()).isNull();
                });
        assertThat(fixtures.orderRpc.openOrders).hasSize(6);
    }

    @Test
    void runOncePlacesPostOnlyQuotesThroughOrderRpc() {
        Fixtures fixtures = new Fixtures(List.of());
        MarketMakerService service = fixtures.service();

        var response = service.runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(response.strategies())
                .singleElement()
                .satisfies(strategy -> {
                    assertThat(strategy.status()).isEqualTo(MarketMakerStrategyStatus.RUNNING);
                    assertThat(strategy.productLine()).isEqualTo(ProductLine.LINEAR_PERPETUAL);
                });
        assertThat(fixtures.orderRpc.placeRequests).hasSize(6);
        assertThat(fixtures.orderRpc.placeRequests)
                .allSatisfy(request -> {
                    assertThat(request.timeInForce()).isEqualTo(TimeInForce.GTX);
                    assertThat(request.postOnly()).isTrue();
                    assertThat(request.orderType()).isEqualTo(OrderType.LIMIT);
                    assertThat(request.userId()).isEqualTo(900001L);
                });
        assertThat(fixtures.orderRpc.productLinesDuringOpenOrders)
                .containsOnly(ProductLine.LINEAR_PERPETUAL);
        assertThat(fixtures.orderRpc.productLinesDuringPlace)
                .containsOnly(ProductLine.LINEAR_PERPETUAL);
    }

    @Test
    void spotColdStartUsesMarkPriceWhenTheLocalBookIsEmpty() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.productLine = ProductLine.SPOT;
        fixtures.instrumentId = "48";
        fixtures.bestBidTicks = 0;
        fixtures.bestAskTicks = 0;
        MarketMakerService service = fixtures.service();

        service.runOnce(new MarketMakerRunRequest("47", fixtures.instrumentId, ProductLine.SPOT));

        assertThat(fixtures.orderRpc.placeRequests).isNotEmpty();
        assertThat(fixtures.orderRpc.placeRequests)
                .allSatisfy(request -> assertThat(request.priceTicks()).isPositive());
    }

    @Test
    void spotInventoryLimitUsesQuantityStepsInsteadOfSmallestAssetUnits() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.productLine = ProductLine.SPOT;
        fixtures.instrumentId = "48";
        fixtures.quantityStepUnits = 10_000_000L;
        MarketMakerService service = fixtures.service();

        service.runOnce(new MarketMakerRunRequest("47", fixtures.instrumentId, ProductLine.SPOT));

        // 1 billion asset units is 100 steps, below the configured 1,000-step limit.
        assertThat(fixtures.orderRpc.placeRequests)
                .anyMatch(order -> order.side() == OrderSide.BUY);
        assertThat(fixtures.orderRpc.placeRequests)
                .anyMatch(order -> order.side() == OrderSide.SELL);
    }

    @Test
    void runOnceSplitsQuoteBatchesAtTheOrderServiceLimit() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.orderRpc.batchSupported = true;
        fixtures.orderLevels = 20;
        MarketMakerService service = fixtures.service();

        service.runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.batchPlaceRequests).hasSize(2);
        assertThat(fixtures.orderRpc.batchPlaceRequests.get(0).orders()).hasSize(20);
        assertThat(fixtures.orderRpc.batchPlaceRequests.get(1).orders()).hasSize(10);
        assertThat(fixtures.orderRpc.placeRequests).hasSize(30);
    }

    @Test
    void runOnceDoesNotRunStrategiesFromAnotherProductLine() {
        Fixtures fixtures = new Fixtures(List.of());
        MarketMakerService service = fixtures.service();

        service.runOnce(new MarketMakerRunRequest("47", "1", ProductLine.INVERSE_PERPETUAL));

        assertThat(fixtures.orderRpc.placeRequests).isEmpty();
        assertThat(fixtures.orderRpc.cancelRequests).isEmpty();
    }

    @Test
    void enabledReferenceMarketDoesNotQuoteWithoutFreshBook() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.referenceMarketEnabled = true;

        var result = fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.placeRequests).isEmpty();
        assertThat(result.strategies())
                .singleElement()
                .satisfies(strategy -> {
                    assertThat(strategy.status()).isEqualTo(MarketMakerStrategyStatus.DEGRADED);
                    assertThat(strategy.lastError()).contains("REFERENCE_MARKET_UNAVAILABLE");
                });
        assertThat(fixtures.runEventRepository.events)
                .noneMatch(event -> event.eventType().equals("CYCLE_SUCCESS"));
    }

    @Test
    void missingReferenceBookKeepsOwnedQuotesAndRecoversWhenTheBookReturns() {
        for (ProductLine line : List.of(ProductLine.SPOT, ProductLine.LINEAR_PERPETUAL)) {
            String symbol = line == ProductLine.SPOT ? "48" : "1";
            String prefix = accountPrefix(line, "47", symbol, 900001L);
            var bid =
                    order(
                            7L,
                            900001L,
                            prefix + "b0-1",
                            OrderSide.BUY,
                            49_990L,
                            10L,
                            OrderStatus.ACCEPTED);
            Fixtures fixtures = new Fixtures(List.of(bid));
            fixtures.referenceMarketEnabled = true;
            fixtures.productLine = line;
            fixtures.instrumentId = symbol;
            var available = new java.util.concurrent.atomic.AtomicBoolean();
            var service =
                    fixtures.service(
                            fixtures.runEventRepository,
                            (instrumentId, product, instrument) ->
                                    available.get()
                                            ? new ReferenceOrderBookSnapshot(
                                                    "test",
                                                    "REST",
                                                    instrumentId,
                                                    List.of(
                                                            new ReferenceOrderBookLevel(
                                                                    49_990L, 10L)),
                                                    List.of(
                                                            new ReferenceOrderBookLevel(
                                                                    50_010L, 10L)),
                                                    Instant.now())
                                            : null);

            var blocked = service.runOnce(new MarketMakerRunRequest("47", symbol, line));
            assertThat(fixtures.orderRpc.cancelRequests).isEmpty();
            assertThat(fixtures.orderRpc.placeRequests).isEmpty();
            assertThat(fixtures.orderRpc.openOrders)
                    .extracting(OrderResponse::orderId)
                    .contains(7L);
            assertThat(blocked.strategies())
                    .singleElement()
                    .satisfies(strategy ->
                            assertThat(strategy.status())
                                    .isEqualTo(MarketMakerStrategyStatus.DEGRADED));
            assertThat(fixtures.runEventRepository.events)
                    .filteredOn(event -> event.eventType().equals("CYCLE_FAILED"))
                    .singleElement()
                    .satisfies(event ->
                            assertThat(event.skippedReason())
                                    .isEqualTo("REFERENCE_MARKET_UNAVAILABLE"));

            available.set(true);
            var recovered = service.runOnce(new MarketMakerRunRequest("47", symbol, line));
            assertThat(recovered.strategies())
                    .singleElement()
                    .satisfies(strategy -> {
                        assertThat(strategy.status()).isEqualTo(MarketMakerStrategyStatus.RUNNING);
                        assertThat(strategy.lastError()).isNull();
                    });
            assertThat(fixtures.orderRpc.placeRequests).isNotEmpty();
        }
    }

    @Test
    void matchingQuoteIsNotWithdrawnJustBecauseItHasBeenRestingForDays() {
        String prefix = accountPrefix(ProductLine.LINEAR_PERPETUAL, "47", "1", 900001L);
        var bid =
                orderAt(
                        7L,
                        900001L,
                        prefix + "b0-1",
                        OrderSide.BUY,
                        49_995L,
                        10L,
                        OrderStatus.ACCEPTED,
                        Instant.EPOCH);
        Fixtures fixtures = new Fixtures(List.of(bid));
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.cancelRequests).isEmpty();
        assertThat(fixtures.orderRpc.openOrders).anyMatch(o -> o.orderId() == 7L);
    }

    @Test
    void runOnceCancelsOffTargetOwnedQuotesBeforeReposting() {
        String prefix = accountPrefix(ProductLine.LINEAR_PERPETUAL, "47", "1", 900001L);
        OrderResponse staleBid =
                order(
                        7L,
                        900001L,
                        prefix + "b0-1",
                        OrderSide.BUY,
                        49_000L,
                        10L,
                        OrderStatus.ACCEPTED);
        Fixtures fixtures = new Fixtures(List.of(staleBid));
        fixtures.orderRpc.jsonRoundTripReceipts = true;
        MarketMakerService service = fixtures.service();

        service.runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.cancelRequests)
                .singleElement()
                .extracting(CancelOrderRequest::orderId)
                .isEqualTo(7L);
        assertThat(fixtures.orderRpc.cancelBatchCalls).isEqualTo(1);
        assertThat(fixtures.orderRpc.productLinesDuringCancel)
                .containsOnly(ProductLine.LINEAR_PERPETUAL);
        assertThat(fixtures.orderRpc.placeRequests).hasSize(6);
    }

    @Test
    void smallReferenceSizeChangeKeepsRestingQuoteUntilRefreshThreshold() {
        String prefix = accountPrefix(ProductLine.LINEAR_PERPETUAL, "47", "1", 900001L);
        OrderResponse existingBid =
                orderAt(
                        7L,
                        900001L,
                        prefix + "b0-1",
                        OrderSide.BUY,
                        49_995L,
                        9L,
                        OrderStatus.ACCEPTED,
                        Instant.now());
        Fixtures fixtures = new Fixtures(List.of(existingBid));
        fixtures.quantityRefreshTolerancePpm = 250_000L;

        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.cancelRequests)
                .extracting(CancelOrderRequest::orderId)
                .doesNotContain(7L);
        assertThat(fixtures.orderRpc.openOrders).extracting(OrderResponse::orderId).contains(7L);
    }

    @Test
    void ownOldAskDoesNotPinRisingReferencePrice() {
        String prefix = accountPrefix(ProductLine.LINEAR_PERPETUAL, "47", "1", 900001L);
        Fixtures fixtures =
                new Fixtures(
                        List.of(
                                order(
                                        77L,
                                        900001L,
                                        prefix + "s0-1",
                                        OrderSide.SELL,
                                        50_010L,
                                        100L,
                                        OrderStatus.ACCEPTED)));
        fixtures.markPriceUnits = 5_100_000L;
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.cancelRequests)
                .extracting(CancelOrderRequest::orderId)
                .contains(77L);
        assertThat(fixtures.orderRpc.placeRequests)
                .filteredOn(q -> q.side() == OrderSide.BUY)
                .allSatisfy(q -> assertThat(q.priceTicks()).isGreaterThan(50_010L));
    }

    @Test
    void otherParticipantsAtTheSamePriceStillProtectPostOnlyQuotes() {
        String prefix = accountPrefix(ProductLine.LINEAR_PERPETUAL, "47", "1", 900001L);
        Fixtures fixtures =
                new Fixtures(
                        List.of(
                                order(
                                        77L,
                                        900001L,
                                        prefix + "s0-1",
                                        OrderSide.SELL,
                                        50_010L,
                                        99L,
                                        OrderStatus.ACCEPTED)));
        fixtures.markPriceUnits = 5_100_000L;
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.placeRequests)
                .filteredOn(q -> q.side() == OrderSide.BUY)
                .isEmpty();
    }

    @Test
    void placesEntireDesiredLadderInOneCycle() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;

        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.placeRequests).hasSize(40);
    }

    @Test
    void refillsConsumedSlotsBeforeReplacingTheRemainingLadder() {
        var orders = staleTwentyLevelOrders();
        Fixtures fixtures = new Fixtures(orders.subList(5, orders.size()));
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 40;
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.openOrders).hasSize(40);
        assertThat(fixtures.orderRpc.liveCountsAfterCancel)
                .isNotEmpty()
                .allSatisfy(count -> assertThat(count).isGreaterThanOrEqualTo(37));
    }

    @Test
    void oversizedOldQuoteIsCanceledBeforeNewQuotesConsumeItsRiskBudget() {
        String prefix = accountPrefix(ProductLine.LINEAR_PERPETUAL, "47", "1", 900001L);
        OrderResponse oldBid =
                order(
                        77L,
                        900001L,
                        prefix + "b0-1",
                        OrderSide.BUY,
                        49_000L,
                        10_000L,
                        OrderStatus.ACCEPTED);
        Fixtures fixtures = new Fixtures(List.of(oldBid));

        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.cancelRequests)
                .extracting(CancelOrderRequest::orderId)
                .contains(77L);
        assertThat(fixtures.orderRpc.bidPlacesAtFirstCancel).isZero();
        assertThat(fixtures.orderRpc.placeRequests).hasSize(6);
    }

    @Test
    void replacesStaleLadderWithoutDrainingTheBook() {
        Fixtures fixtures = new Fixtures(staleTwentyLevelOrders());
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;

        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.cancelRequests).hasSize(40);
        assertThat(fixtures.orderRpc.placeRequests).hasSize(40);
        assertThat(fixtures.orderRpc.liveCountsAfterCancel)
                .allSatisfy(count -> assertThat(count).isGreaterThanOrEqualTo(36));
        assertThat(fixtures.orderRpc.openOrders).hasSize(40);
    }

    @Test
    void liquidityBandQuotesUseAmendInsteadOfSeparateCancellation() {
        Fixtures fixtures = new Fixtures(staleTwentyLevelOrders());
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;
        fixtures.liquidityTargetNotionalUnits = 25_000_000;
        fixtures.levelSpacingTicks = 1;
        fixtures.orderRpc.jsonRoundTripReceipts = true;
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.amendRequests)
                .extracting(AmendOrderRequest::orderId)
                .contains(1000L, 2000L);
        assertThat(fixtures.orderRpc.cancelRequests)
                .extracting(CancelOrderRequest::orderId)
                .hasSizeLessThan(38)
                .doesNotContain(1000L, 2000L);
        assertThat(fixtures.orderRpc.openOrders).hasSize(40);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void uncertainOrPartialAmendStopsWithdrawalsAndRequeriesTheActualBook(boolean lostResponse) {
        Fixtures fixtures = new Fixtures(staleTwentyLevelOrders());
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;
        fixtures.liquidityTargetNotionalUnits = 25_000_000;
        fixtures.levelSpacingTicks = 1;
        fixtures.orderRpc.loseNextAmendResponse = lostResponse;
        fixtures.orderRpc.failNextAmendBatch = !lostResponse;
        var service = fixtures.service();
        var first = service.runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(first.strategies())
                .singleElement()
                .satisfies(
                        s -> assertThat(s.status()).isEqualTo(MarketMakerStrategyStatus.DEGRADED));
        assertThat(fixtures.orderRpc.amendRequests).isNotEmpty();
        assertThat(fixtures.orderRpc.cancelRequests).hasSizeLessThanOrEqualTo(4);
        assertThat(fixtures.orderRpc.cancelRequests)
                .extracting(CancelOrderRequest::orderId)
                .doesNotContain(1000L, 2000L);
        service.runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.openOrdersCalls).isEqualTo(2);
        assertThat(fixtures.orderRpc.openOrders).hasSize(40);
        assertThat(
                        fixtures.orderRpc.openOrders.stream()
                                .map(OrderResponse::clientOrderId)
                                .distinct())
                .hasSize(40);
    }

    @Test
    void replacesSmallStaleQuotesBeforeWithdrawingTheDeepBestQuotes() {
        var orders = new ArrayList<>(staleTwentyLevelOrders());
        for (int index = 0; index < 2; index++) {
            var old = orders.get(index);
            orders.set(
                    index,
                    order(
                            old.orderId(),
                            old.userId(),
                            old.clientOrderId(),
                            old.side(),
                            old.priceTicks(),
                            100,
                            old.status()));
        }
        Fixtures fixtures = new Fixtures(orders);
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.cancelRequests)
                .extracting(CancelOrderRequest::orderId)
                .hasSize(40)
                .endsWith(1000L, 2000L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(OrderSide.class)
    void improvingBestPriceMovesTheDeepQuoteBeforeSmallQuotes(OrderSide improvingSide) {
        var orders = new ArrayList<>(staleTwentyLevelOrders());
        for (int index = 0; index < orders.size(); index++) {
            var old = orders.get(index);
            long price =
                    old.priceTicks()
                            + (old.side() != improvingSide
                                    ? 0
                                    : improvingSide == OrderSide.BUY ? -1000 : 1000);
            orders.set(
                    index,
                    order(
                            old.orderId(),
                            old.userId(),
                            old.clientOrderId(),
                            old.side(),
                            price,
                            index < 2 ? 100 : 10,
                            old.status()));
        }
        Fixtures fixtures = new Fixtures(orders);
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.cancelRequests)
                .extracting(CancelOrderRequest::orderId)
                .hasSize(40)
                .startsWith(improvingSide == OrderSide.BUY ? 1000L : 2000L);
    }

    @Test
    void splitsCancellationAtTheOrderServiceBatchLimit() {
        Fixtures fixtures = new Fixtures(staleOrders(30));
        fixtures.orderLevels = 30;
        fixtures.maxOpenOrders = 100;

        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.cancelRequests).hasSize(60);
        assertThat(fixtures.orderRpc.cancelBatchCalls).isEqualTo(10);
        assertThat(fixtures.orderRpc.placeRequests).hasSize(50);
    }

    @Test
    void failedCancellationKeepsItsQuoteSlotUntilTheNextCycle() {
        List<OrderResponse> staleOrders = staleTwentyLevelOrders();
        Fixtures fixtures = new Fixtures(staleOrders);
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;
        fixtures.orderRpc.failedCancelOrderIds.add(staleOrders.get(0).orderId());

        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.cancelRequests).hasSize(4);
        assertThat(fixtures.orderRpc.placeRequests).hasSize(3);
        assertThat(fixtures.orderRpc.openOrders).hasSize(40);
    }

    @Test
    void replacementFailureStopsFurtherCancellation() {
        Fixtures fixtures = new Fixtures(staleTwentyLevelOrders());
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;
        fixtures.orderRpc.batchSupported = false;

        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.cancelRequests).hasSize(4);
        assertThat(fixtures.orderRpc.openOrders).hasSize(36);
        assertThat(fixtures.orderRpc.liveCountsAfterCancel).containsExactly(36);
    }

    @Test
    void lostReplenishmentResponseStopsWithdrawalsAndForcesActualOrderQuery() {
        var existing = staleTwentyLevelOrders();
        Fixtures fixtures = new Fixtures(existing.subList(5, existing.size()));
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 40;
        fixtures.orderRpc.loseNextQuoteResponse = true;
        MarketMakerService service = fixtures.service();

        var first = service.runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(first.strategies())
                .singleElement()
                .satisfies(
                        s -> assertThat(s.status()).isEqualTo(MarketMakerStrategyStatus.DEGRADED));
        assertThat(fixtures.orderRpc.cancelRequests).isEmpty();
        assertThat(fixtures.orderRpc.openOrders).hasSize(40);
        service.runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(fixtures.orderRpc.openOrdersCalls).isEqualTo(2);
        assertThat(fixtures.orderRpc.openOrders).hasSize(40);
        assertThat(
                        fixtures.orderRpc.openOrders.stream()
                                .map(OrderResponse::clientOrderId)
                                .distinct())
                .hasSize(40);
    }

    @Test
    void unavailableOrderSnapshotMustNotBeTreatedAsAnEmptyBook() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.orderRpc.nullOrderSnapshot = true;
        var result = fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        assertThat(result.strategies())
                .singleElement()
                .satisfies(
                        s -> assertThat(s.status()).isEqualTo(MarketMakerStrategyStatus.DEGRADED));
        assertThat(fixtures.orderRpc.placeRequests).isEmpty();
        assertThat(fixtures.orderRpc.cancelRequests).isEmpty();
    }

    @Test
    void correctedTwentyByTwoLifecycleIsVisibleInAdminMetrics() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;
        fixtures.priceTickUnits = 10_000_000L;
        fixtures.markPriceUnits = 7_808_312_833_333L;
        fixtures.bestBidTicks = 780_820L;
        fixtures.bestAskTicks = 780_842L;
        MarketMakerService service = fixtures.service();

        service.runOnce(new MarketMakerRunRequest("47", "1"));
        var metrics = service.adminMetrics(100);

        assertThat(fixtures.orderRpc.placeRequests)
                .hasSize(40)
                .allSatisfy(request -> assertThat(request.quantitySteps()).isPositive());
        assertThat(
                        fixtures.orderRpc.placeRequests.stream()
                                .filter(request -> request.side() == OrderSide.BUY)
                                .map(PlaceOrderRequest::priceTicks)
                                .distinct())
                .hasSize(20);
        assertThat(
                        fixtures.orderRpc.placeRequests.stream()
                                .filter(request -> request.side() == OrderSide.SELL)
                                .map(PlaceOrderRequest::priceTicks)
                                .distinct())
                .hasSize(20);
        long highestBid =
                fixtures.orderRpc.placeRequests.stream()
                        .filter(request -> request.side() == OrderSide.BUY)
                        .mapToLong(PlaceOrderRequest::priceTicks)
                        .max()
                        .orElseThrow();
        long lowestAsk =
                fixtures.orderRpc.placeRequests.stream()
                        .filter(request -> request.side() == OrderSide.SELL)
                        .mapToLong(PlaceOrderRequest::priceTicks)
                        .min()
                        .orElseThrow();
        assertThat(highestBid).isLessThan(lowestAsk);
        assertThat(metrics.rows())
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.ownedOpenOrders()).isEqualTo(40L);
                    assertThat(row.ownedBidOrders()).isEqualTo(20L);
                    assertThat(row.ownedAskOrders()).isEqualTo(20L);
                    assertThat(row.desiredQuoteCount()).isEqualTo(40L);
                    assertThat(row.matchedDesiredQuotes()).isEqualTo(40L);
                    assertThat(row.missingDesiredQuotes()).isZero();
                    assertThat(row.staleOwnedOrders()).isZero();
                    assertThat(row.markPriceTicks()).isEqualTo(780_831L);
                    assertThat(row.bestBidTicks()).isEqualTo(780_820L);
                    assertThat(row.bestAskTicks()).isEqualTo(780_842L);
                    assertThat(row.quoteCoveragePpm()).isEqualTo(1_000_000L);
                });
    }

    @Test
    void tinyAnchorDepthReductionIsVisibleInAdminMetrics() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.orderLevels = 20;
        fixtures.maxOpenOrders = 60;
        fixtures.priceTickUnits = 100_000_000_000L;
        fixtures.markPriceUnits = 7_808_312_833_333L;
        fixtures.bestBidTicks = 77L;
        fixtures.bestAskTicks = 79L;
        MarketMakerService service = fixtures.service();

        service.runOnce(new MarketMakerRunRequest("47", "1"));
        var metrics = service.adminMetrics(100);

        assertThat(fixtures.orderRpc.placeRequests).hasSize(2);
        assertThat(metrics.rows())
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.desiredBidQuotes()).isEqualTo(1L);
                    assertThat(row.desiredAskQuotes()).isEqualTo(1L);
                });
        assertThat(metrics.anomalies())
                .extracting(MarketMakerAdminModels.MarketMakerAnomaly::type)
                .contains("REDUCED_DISTINCT_DEPTH");
    }

    @Test
    void restartedProviderDoesNotReuseClientOrderIdsFromPreviousInstance() {
        Fixtures first = new Fixtures(List.of());
        first.service().runOnce(new MarketMakerRunRequest("47", "1"));
        List<String> firstIds =
                first.orderRpc.placeRequests.stream()
                        .map(PlaceOrderRequest::clientOrderId)
                        .toList();

        Fixtures second = new Fixtures(List.of());
        second.service().runOnce(new MarketMakerRunRequest("47", "1"));
        List<String> secondIds =
                second.orderRpc.placeRequests.stream()
                        .map(PlaceOrderRequest::clientOrderId)
                        .toList();

        assertThat(secondIds).doesNotContainAnyElementsOf(firstIds);
        assertThat(secondIds).allSatisfy(id -> assertThat(id).startsWith("mm-"));
    }

    @Test
    void reusesLocalOrderSnapshotBetweenFastCycles() {
        Fixtures fixtures = new Fixtures(List.of());
        MarketMakerService service = fixtures.service();

        service.runOnce(new MarketMakerRunRequest("47", "1"));
        service.runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(fixtures.orderRpc.openOrdersCalls).isEqualTo(1);
        assertThat(fixtures.orderRpc.placeRequests).hasSize(6);
    }

    @Test
    void confirmedRejectionRetriedAfterCancelUsesNewOrderIdentityInSameCycle() {
        var old = new ArrayList<>(staleOrders(3));
        old.removeIf(order -> order.clientOrderId().contains("-b0-"));
        Fixtures fixtures = new Fixtures(old);
        fixtures.orderRpc.rejectQuoteBatch = true;
        fixtures.service().runOnce(new MarketMakerRunRequest("47", "1"));
        var requests =
                fixtures.orderRpc.batchPlaceRequests.stream()
                        .flatMap(b -> b.orders().stream())
                        .toList();
        assertThat(requests.stream().filter(r -> r.clientOrderId().contains("-b0-")).count())
                .isGreaterThan(1);
        assertThat(requests).extracting(PlaceOrderRequest::clientOrderId).doesNotHaveDuplicates();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {0, 10, -10})
    void liquidityFreshnessUsesTimeAfterTheBookQuery(long ageSeconds) {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.bookAgeSeconds = ageSeconds;
        var metrics = fixtures.service().adminMetrics(100);
        assertThat(metrics.rows())
                .singleElement()
                .satisfies(row -> assertThat(row.liquidity().fresh()).isEqualTo(ageSeconds == 0));
    }

    @Test
    void liquidityMetricsAcceptNativeAscendingBids() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.ascendingDepth = true;
        var metrics = fixtures.service().adminMetrics(100);
        assertThat(metrics.rows())
                .singleElement()
                .satisfies(row ->
                        assertThat(row.liquidity().bidNotionalWithinBandUnits())
                                .isEqualTo(14_996_800L));
    }

    @Test
    void liquidityMetricsExposeMissingLargeOrderDepthInsteadOfCountingOnlyLevels() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.liquidityTargetNotionalUnits = 500_000_000L;
        var metrics = fixtures.service().adminMetrics(100);
        assertThat(metrics.rows())
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.liquidity().slippagePpm()).isEqualTo(100);
                    assertThat(row.liquidity().bidNotionalWithinBandUnits()).isEqualTo(4_999_000L);
                    assertThat(row.liquidity().askNotionalWithinBandUnits()).isEqualTo(5_001_000L);
                    assertThat(row.qualityStatus()).isEqualTo("CRITICAL");
                });
        assertThat(metrics.anomalies())
                .anySatisfy(anomaly ->
                        assertThat(anomaly.type()).isEqualTo("INSUFFICIENT_EXECUTABLE_DEPTH"));
    }

    @Test
    void adminMetricsReportsQuoteQualityAndAnomalies() {
        Fixtures fixtures = new Fixtures(List.of());
        MarketMakerService service = fixtures.service();

        var metrics = service.adminMetrics(100);

        assertThat(metrics.nodeId()).isEqualTo("mm-test");
        assertThat(metrics.totals().strategyCount()).isEqualTo(1L);
        assertThat(metrics.totals().metricRows()).isEqualTo(1L);
        assertThat(metrics.totals().criticalAnomalies()).isEqualTo(1L);
        assertThat(metrics.totals().warnAnomalies()).isEqualTo(1L);
        assertThat(metrics.rows())
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.strategyId()).isEqualTo("47");
                    assertThat(row.productLine()).isEqualTo(ProductLine.LINEAR_PERPETUAL);
                    assertThat(row.instrumentId()).isEqualTo("1");
                    assertThat(row.accountId()).isEqualTo(900001L);
                    assertThat(row.qualityStatus()).isEqualTo("CRITICAL");
                    assertThat(row.desiredQuoteCount()).isEqualTo(6L);
                    assertThat(row.missingDesiredQuotes()).isEqualTo(6L);
                    assertThat(row.ownedOpenOrders()).isZero();
                    assertThat(row.quoteCoveragePpm()).isZero();
                    assertThat(row.bestBidTicks()).isEqualTo(49_990L);
                    assertThat(row.bestAskTicks()).isEqualTo(50_010L);
                    assertThat(row.markPriceTicks()).isEqualTo(50_000L);
                });
        assertThat(metrics.anomalies())
                .extracting(MarketMakerAdminModels.MarketMakerAnomaly::type)
                .containsExactlyInAnyOrder("MISSING_DESIRED_QUOTES", "NO_LIVE_QUOTES");
    }

    @Test
    void updateStrategyConfigAppliesPersistentOverridesToQuotePlanning() {
        Fixtures fixtures = new Fixtures(List.of());
        MarketMakerService service = fixtures.service();

        var config =
                service.updateStrategyConfig(
                        "47",
                        new MarketMakerAdminModels.MarketMakerStrategyConfigUpdateRequest(
                                true, 25L, "CROSS", 40L, 12L, 500L, 500_000L, 2, "quote tuning"),
                        "1001");
        service.runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(config.effective().baseQuantitySteps()).isEqualTo(25L);
        assertThat(config.effective().orderLevels()).isEqualTo(2);
        assertThat(config.override().updatedByAdminUserId()).isEqualTo("1001");
        assertThat(fixtures.orderRpc.placeRequests).hasSize(4);
        assertThat(fixtures.orderRpc.placeRequests)
                .allSatisfy(request -> assertThat(request.quantitySteps()).isEqualTo(25L));
    }

    @Test
    void runOnceRecordsStrategyRunEvents() {
        Fixtures fixtures = new Fixtures(List.of());
        FakeRunEventRepository runEventRepository = new FakeRunEventRepository();
        MarketMakerService service = fixtures.service(runEventRepository);

        service.runOnce(new MarketMakerRunRequest("47", "1"));

        assertThat(runEventRepository.events)
                .extracting(MarketMakerRunEventWrite::eventType)
                .contains("QUOTE_RECONCILED", "CYCLE_SUCCESS");
        assertThat(runEventRepository.events)
                .filteredOn(event -> "QUOTE_RECONCILED".equals(event.eventType()))
                .singleElement()
                .satisfies(event -> {
                    assertThat(event.strategyId()).isEqualTo("47");
                    assertThat(event.productLine()).isEqualTo(ProductLine.LINEAR_PERPETUAL);
                    assertThat(event.instrumentId()).isEqualTo("1");
                    assertThat(event.accountId()).isEqualTo(900001L);
                    assertThat(event.submittedOrders()).isEqualTo(6L);
                });
    }

    @Test
    void runLogsDelegatesNativeQueryAndBoundFiltersToRepository() {
        Fixtures fixtures = new Fixtures(List.of());
        FakeRunEventRepository runEventRepository = new FakeRunEventRepository();
        MarketMakerService service = fixtures.service(runEventRepository);
        Instant createdAt = Instant.parse("2026-07-03T00:00:00Z");
        runEventRepository.runEventPage =
                new CursorPage<>(
                        List.of(
                                new MarketMakerRunEventRecord(
                                        77L,
                                        "47",
                                        ProductLine.LINEAR_PERPETUAL,
                                        "1",
                                        900001L,
                                        "mm-test",
                                        9L,
                                        "QUOTE_RECONCILED",
                                        2L,
                                        1L,
                                        0L,
                                        null,
                                        null,
                                        createdAt)),
                        "next",
                        true,
                        "createdAt.desc",
                        25);

        var response =
                service.runLogs(
                        ProductLine.LINEAR_PERPETUAL,
                        "47",
                        "1",
                        900001L,
                        "QUOTE_RECONCILED",
                        new MarketMakerRunEventPageQuery(25, Instant.EPOCH, 9L, true));

        assertThat(response.events())
                .singleElement()
                .satisfies(event -> assertThat(event.eventId()).isEqualTo(77L));
        assertThat(response.nextCursor()).isEqualTo("next");
        assertThat(response.hasMore()).isTrue();
        assertThat(response.sort()).isEqualTo("createdAt.desc");
        assertThat(response.limit()).isEqualTo(25);
        assertThat(runEventRepository.lastRunEventsPageProductLine)
                .isEqualTo(ProductLine.LINEAR_PERPETUAL);
        assertThat(runEventRepository.lastRunEventsPageStrategyId).isEqualTo("47");
        assertThat(runEventRepository.lastRunEventsPageSymbol).isEqualTo("1");
        assertThat(runEventRepository.lastRunEventsPageQuery)
                .isEqualTo(new MarketMakerRunEventPageQuery(25, Instant.EPOCH, 9L, true));
    }

    private static String accountPrefix(
            ProductLine productLine, String strategyId, String instrumentId, long accountId) {
        CRC32 crc32 = new CRC32();
        crc32.update(
                (productLine.name() + ":" + strategyId + ":" + instrumentId)
                        .getBytes(StandardCharsets.UTF_8));
        return "mm-" + Long.toUnsignedString(crc32.getValue(), 36) + "-" + accountId + "-";
    }

    private static OrderResponse order(
            long orderId,
            long userId,
            String clientOrderId,
            OrderSide side,
            long priceTicks,
            long remainingQuantity,
            OrderStatus status) {
        return orderAt(
                orderId,
                userId,
                clientOrderId,
                side,
                priceTicks,
                remainingQuantity,
                status,
                Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    void externalPrintCopiesTheTakerSideAndStopsAtTheVisibleBook() {
        Fixtures fixtures = new Fixtures(List.of());
        fixtures.tradeEnabled = true;
        fixtures.service(
                        fixtures.runEventRepository,
                        tape(
                                List.of(
                                        new ExternalTrade(
                                                "sell-1",
                                                OrderSide.SELL,
                                                49_990L,
                                                10_000L,
                                                Instant.now()),
                                        new ExternalTrade(
                                                "buy-1",
                                                OrderSide.BUY,
                                                50_010L,
                                                1L,
                                                Instant.now()))))
                .runOnce(new MarketMakerRunRequest("47", "1"));
        var trades =
                fixtures.orderRpc.placeRequests.stream()
                        .filter(request -> request.orderType() == OrderType.MARKET)
                        .toList();
        assertThat(trades)
                .extracting(PlaceOrderRequest::side)
                .containsExactlyInAnyOrder(OrderSide.SELL, OrderSide.BUY);
        assertThat(trades)
                .filteredOn(request -> request.side() == OrderSide.SELL)
                .singleElement()
                .satisfies(request -> assertThat(request.quantitySteps()).isEqualTo(10L));
        assertThat(trades)
                .filteredOn(request -> request.side() == OrderSide.BUY)
                .singleElement()
                .satisfies(request -> assertThat(request.quantitySteps()).isEqualTo(1L));
    }

    private static ReferenceMarketProvider tape(int buys, OrderSide side) {
        List<ExternalTrade> prints = new ArrayList<>();
        for (int i = 0; i < buys; i++) {
            prints.add(new ExternalTrade("print-" + i, side, 50_010L, 1L, Instant.now()));
        }
        return tape(prints);
    }

    private static ReferenceMarketProvider tape(List<ExternalTrade> prints) {
        ArrayDeque<ExternalTrade> queue = new ArrayDeque<>(prints);
        return new ReferenceMarketProvider() {
            @Override
            public ReferenceOrderBookSnapshot snapshot(
                    String instrumentId, ProductLine productLine, InstrumentResponse instrument) {
                return null;
            }

            @Override
            public List<ExternalTrade> drainTrades(
                    String instrumentId, ProductLine productLine, int limit) {
                List<ExternalTrade> drained = new ArrayList<>();
                while (drained.size() < limit && !queue.isEmpty()) drained.add(queue.removeFirst());
                return drained;
            }
        };
    }

    private static List<OrderResponse> staleTwentyLevelOrders() {
        return staleOrders(20);
    }

    private static List<OrderResponse> staleOrders(int levels) {
        String prefix = accountPrefix(ProductLine.LINEAR_PERPETUAL, "47", "1", 900001L);
        List<OrderResponse> orders = new ArrayList<>();
        for (int level = 0; level < levels; level++) {
            orders.add(
                    order(
                            1_000L + level,
                            900001L,
                            prefix + "b" + level + "-1",
                            OrderSide.BUY,
                            49_998L - 10L * level,
                            10L,
                            OrderStatus.ACCEPTED));
            orders.add(
                    order(
                            2_000L + level,
                            900001L,
                            prefix + "s" + level + "-1",
                            OrderSide.SELL,
                            50_002L + 10L * level,
                            10L,
                            OrderStatus.ACCEPTED));
        }
        return List.copyOf(orders);
    }

    private static OrderResponse orderAt(
            long orderId,
            long userId,
            String clientOrderId,
            OrderSide side,
            long priceTicks,
            long remainingQuantity,
            OrderStatus status,
            Instant now) {
        return new OrderResponse(
                orderId,
                userId,
                clientOrderId,
                "1",
                side,
                OrderType.LIMIT,
                TimeInForce.GTX,
                priceTicks,
                remainingQuantity,
                0L,
                remainingQuantity,
                MarginMode.CROSS,
                PositionSide.NET,
                -100L,
                500L,
                false,
                true,
                status,
                null,
                now,
                now);
    }

    private static final class Fixtures {
        private final FakeOrderRpc orderRpc;
        private final FakeRunEventRepository runEventRepository = new FakeRunEventRepository();
        private List<Long> accountIds = List.of(900001L);
        private boolean userStateUnavailable;
        private boolean tradeEnabled;
        private boolean referenceMarketEnabled;
        private long quantityRefreshTolerancePpm;
        private long liquidityTargetNotionalUnits;
        private long levelSpacingTicks = 10;
        private boolean ascendingDepth;
        private Long bookAgeSeconds;
        private int tradeBatchSize = 1;
        private int orderLevels = 3;
        private int maxOpenOrders = 30;
        private long priceTickUnits = 100L;
        private long quantityStepUnits = 1L;
        private long markPriceUnits = 5_000_000L;
        private long bestBidTicks = 49_990L;
        private long bestAskTicks = 50_010L;
        private ProductLine productLine = ProductLine.LINEAR_PERPETUAL;
        private String instrumentId = "1";

        private Fixtures(List<OrderResponse> openOrders) {
            this.orderRpc = new FakeOrderRpc(openOrders);
        }

        private MarketMakerService service() {
            return service(runEventRepository, ReferenceMarketProvider.disabled());
        }

        private MarketMakerService service(MarketMakerRunEventRepository runEventRepository) {
            return service(runEventRepository, ReferenceMarketProvider.disabled());
        }

        private MarketMakerService service(
                MarketMakerRunEventRepository runEventRepository,
                ReferenceMarketProvider referenceMarketProvider) {
            MarketMakerProperties properties = properties();
            InstrumentSnapshotCache snapshotCache = new InstrumentSnapshotCache();
            snapshotCache.replace(
                    productLine,
                    List.of(
                            new FakeInstrumentRpc(priceTickUnits, quantityStepUnits)
                                    .latest(Integer.parseInt(instrumentId), productLine)));
            var bookSource =
                    new FakeMarketDataRpc(
                            bestBidTicks, bestAskTicks, ascendingDepth, bookAgeSeconds);
            MakerAeronTradingGateway aeronGateway = Mockito.mock(MakerAeronTradingGateway.class);
            Mockito.when(
                            aeronGateway.orderBook(
                                    Mockito.any(), Mockito.anyString(), Mockito.anyInt()))
                    .thenAnswer(
                            inv -> bookSource.orderBook(inv.getArgument(1), inv.getArgument(2)));
            Mockito.when(
                            aeronGateway.openOrders(
                                    Mockito.any(),
                                    Mockito.anyLong(),
                                    Mockito.anyString(),
                                    Mockito.anyInt()))
                    .thenAnswer(inv -> {
                        orderRpc.productLinesDuringOpenOrders.add(inv.getArgument(0));
                        var resp =
                                orderRpc.openOrders(
                                        inv.getArgument(1),
                                        inv.getArgument(2),
                                        inv.getArgument(3),
                                        null);
                        if (resp == null || resp.orders() == null)
                            throw new IllegalStateException("open order snapshot is unavailable");
                        return List.copyOf(resp.orders());
                    });
            Mockito.when(aeronGateway.userState(Mockito.any(), Mockito.anyLong()))
                    .thenAnswer(inv -> {
                        if (userStateUnavailable) throw new IllegalStateException("unavailable");
                        return null;
                    });
            Mockito.when(aeronGateway.place(Mockito.any(), Mockito.any()))
                    .thenAnswer(inv -> {
                        orderRpc.productLinesDuringPlace.add(inv.getArgument(0));
                        return orderRpc.place(inv.getArgument(1));
                    });
            Mockito.when(aeronGateway.placeBatch(Mockito.any(), Mockito.any()))
                    .thenAnswer(inv -> {
                        orderRpc.productLinesDuringPlace.add(inv.getArgument(0));
                        return orderRpc.placeBatch(inv.getArgument(1));
                    });
            Mockito.when(aeronGateway.amendBatch(Mockito.any(), Mockito.any()))
                    .thenAnswer(inv -> orderRpc.amendBatch(inv.getArgument(1)));
            Mockito.when(aeronGateway.cancelBatch(Mockito.any(), Mockito.any()))
                    .thenAnswer(inv -> {
                        orderRpc.productLinesDuringCancel.add(inv.getArgument(0));
                        return orderRpc.cancelBatch(inv.getArgument(1));
                    });
            return new MarketMakerService(
                    properties,
                    markPriceCache(),
                    new QuotePlanner(),
                    referenceMarketProvider,
                    new FakeOverrideStore(properties),
                    runEventRepository,
                    snapshotCache,
                    aeronGateway);
        }

        private MarketMakerMarkPriceCache markPriceCache() {
            MarketMakerMarkPriceCache cache = new MarketMakerMarkPriceCache();
            Instant now = Instant.now();
            BigDecimal price = BigDecimal.valueOf(50_000L);
            cache.update(
                    new MarkPriceEvent(
                            productLine,
                            instrumentId,
                            1L,
                            markPriceUnits,
                            50_000L,
                            price,
                            price,
                            null,
                            price,
                            price,
                            price,
                            BigDecimal.valueOf(bestBidTicks),
                            BigDecimal.valueOf(bestAskTicks),
                            BigDecimal.ZERO,
                            now.plusSeconds(3600),
                            3600L,
                            BigDecimal.ZERO,
                            60L,
                            BigDecimal.valueOf(49_000L),
                            BigDecimal.valueOf(51_000L),
                            1L,
                            PriceStatus.HEALTHY,
                            now,
                            now));
            return cache;
        }

        private MarketMakerProperties properties() {
            MarketMakerProperties properties = new MarketMakerProperties();
            properties.setProductLine(productLine);
            properties.getReferenceMarket().setEnabled(referenceMarketEnabled);
            properties.getTrade().setEnabled(tradeEnabled);
            properties.getTrade().setOrdersPerBatch(tradeBatchSize);
            properties.getTrade().setAccountIds(List.of(900002L));
            properties.getEngine().setNodeId("mm-test");
            properties.getQuoting().setOrderLevels(orderLevels);
            properties.getQuoting().setMinSpreadTicks(10L);
            properties.getQuoting().setLevelSpacingTicks(levelSpacingTicks);
            properties.getQuoting().setRefreshThresholdTicks(2L);
            properties.getQuoting().setQuantityRefreshTolerancePpm(quantityRefreshTolerancePpm);
            properties
                    .getQuoting()
                    .setLinearLiquidityTargetNotionalUnits(liquidityTargetNotionalUnits);
            properties.getQuoting().setMaxOpenOrdersPerAccountSymbol(maxOpenOrders);
            properties.getRisk().setMaxInventorySteps(1000L);
            MarketMakerProperties.Strategy strategy = new MarketMakerProperties.Strategy();
            strategy.setStrategyId("47");
            strategy.setProductLine(productLine);
            strategy.setEnabled(true);
            strategy.setAccountIds(accountIds);
            strategy.setInstrumentIds(List.of(instrumentId));
            strategy.setBaseQuantitySteps(10L);
            strategy.setMarginMode(MarginMode.CROSS);
            properties.setStrategies(List.of(strategy));
            return properties;
        }
    }

    private static final class FakeOverrideStore implements MarketMakerStrategyOverrideStore {
        private final MarketMakerProperties configured;

        FakeOverrideStore(MarketMakerProperties configured) {
            this.configured = configured;
        }

        @Override
        public List<
                        com.surprising.marketmaker.provider.model.MakerModels
                                .MarketMakerStrategyDefinition>
                definitions() {
            return configured.getStrategies().stream()
                    .map(s ->
                            new com.surprising.marketmaker.provider.model.MakerModels
                                    .MarketMakerStrategyDefinition(
                                    s.getStrategyId(),
                                    s.getProductLine(),
                                    s.isEnabled(),
                                    s.getAccountIds(),
                                    s.getInstrumentIds(),
                                    s.getBaseQuantitySteps(),
                                    s.getMarginMode(),
                                    s.getSpreadTicks(),
                                    s.getLevelSpacingTicks(),
                                    s.getMaxInventorySteps() == null
                                            ? configured.getRisk().getMaxInventorySteps()
                                            : s.getMaxInventorySteps(),
                                    s.getMaxInventorySkewPpm() == null
                                            ? configured.getRisk().getMaxInventorySkewPpm()
                                            : s.getMaxInventorySkewPpm(),
                                    s.getOrderLevels() == null
                                            ? configured.getQuoting().getOrderLevels()
                                            : s.getOrderLevels(),
                                    s.getInitialAnchorPriceTicks(),
                                    1L))
                    .toList();
        }

        @Override
        public com.surprising.marketmaker.provider.model.MakerModels.MarketMakerStrategyDefinition
                saveDefinition(
                        com.surprising.marketmaker.provider.model.MakerModels
                                        .MarketMakerStrategyDefinition
                                definition) {
            throw new UnsupportedOperationException();
        }

        private final Map<String, StrategyConfigOverride> overrides = new HashMap<>();

        @Override
        public List<StrategyConfigOverride> findAll() {
            return List.copyOf(overrides.values());
        }

        @Override
        public Optional<StrategyConfigOverride> find(ProductLine productLine, String strategyId) {
            return Optional.ofNullable(overrides.get(key(productLine, strategyId)));
        }

        @Override
        public StrategyConfigOverride save(StrategyConfigOverride override) {
            String key = key(override.productLine(), override.strategyId());
            long version = overrides.containsKey(key) ? overrides.get(key).version() + 1L : 1L;
            StrategyConfigOverride saved =
                    new StrategyConfigOverride(
                            override.strategyId(),
                            override.productLine(),
                            override.enabled(),
                            override.baseQuantitySteps(),
                            override.marginMode(),
                            override.spreadTicks(),
                            override.levelSpacingTicks(),
                            override.maxInventorySteps(),
                            override.maxInventorySkewPpm(),
                            override.orderLevels(),
                            override.updatedByAdminUserId(),
                            override.reason(),
                            override.updatedAt(),
                            version);
            overrides.put(key, saved);
            return saved;
        }

        @Override
        public void delete(ProductLine productLine, String strategyId) {
            overrides.remove(key(productLine, strategyId));
        }

        private String key(ProductLine productLine, String strategyId) {
            return productLine.name() + ":" + strategyId;
        }
    }

    private static final class FakeRunEventRepository implements MarketMakerRunEventRepository {
        private final List<MarketMakerRunEventWrite> events = new ArrayList<>();
        private CursorPage<MarketMakerRunEventRecord> runEventPage =
                new CursorPage<>(List.of(), null, false, "createdAt.desc", 100);
        private String lastRunEventsPageStrategyId;
        private ProductLine lastRunEventsPageProductLine;
        private String lastRunEventsPageSymbol;
        private Long lastRunEventsPageAccountId;
        private String lastRunEventsPageEventType;
        private int lastRunEventsPageLimit;
        private MarketMakerRunEventPageQuery lastRunEventsPageQuery;

        @Override
        public void record(MarketMakerRunEventWrite event) {
            events.add(event);
        }

        @Override
        public CursorPage<MarketMakerRunEventRecord> findPage(
                ProductLine productLine,
                String strategyId,
                String instrumentId,
                Long accountId,
                String eventType,
                MarketMakerRunEventPageQuery query) {
            lastRunEventsPageProductLine = productLine;
            lastRunEventsPageStrategyId = strategyId;
            lastRunEventsPageSymbol = instrumentId;
            lastRunEventsPageAccountId = accountId;
            lastRunEventsPageEventType = eventType;
            lastRunEventsPageLimit = query.limit();
            lastRunEventsPageQuery = query;
            return runEventPage;
        }
    }

    private static final class FakeOrderRpc {
        private final List<OrderResponse> openOrders;
        private final List<PlaceOrderRequest> placeRequests = new ArrayList<>();
        private final List<CancelOrderRequest> cancelRequests = new ArrayList<>();
        private final List<ProductLine> productLinesDuringPlace = new ArrayList<>();
        private final List<ProductLine> productLinesDuringCancel = new ArrayList<>();
        private final List<ProductLine> productLinesDuringOpenOrders = new ArrayList<>();
        private final List<BatchPlaceOrderRequest> batchPlaceRequests = new ArrayList<>();
        private final List<Long> failedCancelOrderIds = new ArrayList<>();
        private boolean batchSupported = true;
        private boolean loseNextQuoteResponse;
        private boolean nullOrderSnapshot;
        private boolean rejectMarketBatch;
        private boolean rejectQuoteBatch;
        private boolean omitMarketBatchDetails;
        private boolean jsonRoundTripReceipts;
        private int openOrdersCalls;
        private int cancelBatchCalls;
        private final List<AmendOrderRequest> amendRequests = new ArrayList<>();
        private boolean loseNextAmendResponse;
        private boolean failNextAmendBatch;
        private long bidPlacesAtFirstCancel = -1;
        private final List<Integer> liveCountsAfterCancel = new ArrayList<>();

        private FakeOrderRpc(List<OrderResponse> openOrders) {
            this.openOrders = new ArrayList<>(openOrders);
        }

        public OrderCommandReceipt place(PlaceOrderRequest request) {
            placeRequests.add(request);
            OrderResponse placed =
                    orderAt(
                            1000L + placeRequests.size(),
                            request.userId(),
                            request.clientOrderId(),
                            request.side(),
                            request.priceTicks(),
                            request.quantitySteps(),
                            OrderStatus.ACCEPTED,
                            Instant.now());
            openOrders.add(placed);
            return terminal(placed);
        }

        public OrderCommandReceipt placeBatch(BatchPlaceOrderRequest request) {
            if (!batchSupported) {
                throw new UnsupportedOperationException();
            }
            batchPlaceRequests.add(request);
            List<OrderBatchItemResponse> results = new ArrayList<>();
            for (int i = 0; i < request.orders().size(); i++) {
                PlaceOrderRequest placeRequest = request.orders().get(i);
                if (rejectQuoteBatch && placeRequest.orderType() == OrderType.LIMIT) {
                    results.add(
                            new OrderBatchItemResponse(
                                    i, false, "INSUFFICIENT_AVAILABLE_BALANCE", null));
                    continue;
                }
                if (rejectMarketBatch && placeRequest.orderType() == OrderType.MARKET) {
                    results.add(new OrderBatchItemResponse(i, false, "INSUFFICIENT_BALANCE", null));
                    continue;
                }
                placeRequests.add(placeRequest);
                OrderResponse placed =
                        orderAt(
                                2_000L + batchPlaceRequests.size() * 100L + i,
                                placeRequest.userId(),
                                placeRequest.clientOrderId(),
                                placeRequest.side(),
                                placeRequest.priceTicks(),
                                placeRequest.quantitySteps(),
                                OrderStatus.ACCEPTED,
                                Instant.now());
                openOrders.add(placed);
                results.add(
                        new OrderBatchItemResponse(
                                i,
                                true,
                                "completed",
                                omitMarketBatchDetails
                                                && placeRequest.orderType() == OrderType.MARKET
                                        ? null
                                        : placed));
            }
            if (loseNextQuoteResponse) {
                loseNextQuoteResponse = false;
                throw new IllegalStateException("response lost after Core accepted orders");
            }
            return terminal(new OrderBatchResponse(results.size(), results.size(), 0, results));
        }

        public TestOrderResponse test(PlaceOrderRequest request) {
            throw new UnsupportedOperationException();
        }

        public OrderCommandReceipt amend(AmendOrderRequest request) {
            amendRequests.add(request);
            var original =
                    openOrders.stream()
                            .filter(o -> o.orderId() == request.orderId())
                            .findFirst()
                            .orElseThrow();
            var replacement =
                    orderAt(
                            100_000L + amendRequests.size(),
                            request.userId(),
                            request.newClientOrderId(),
                            original.side(),
                            request.priceTicks(),
                            request.quantitySteps(),
                            OrderStatus.ACCEPTED,
                            Instant.now());
            openOrders.removeIf(o -> o.orderId() == request.orderId());
            openOrders.add(replacement);
            if (loseNextAmendResponse) {
                loseNextAmendResponse = false;
                return terminal(null);
            }
            return terminal(new AmendOrderResponse(original, replacement, true, "amended"));
        }

        public OrderCommandReceipt amendBatch(BatchAmendOrdersRequest request) {
            var results =
                    new ArrayList<
                            com.surprising.trading.api.model.TradingApiModels
                                    .AmendOrderBatchItemResponse>();
            boolean lose = loseNextAmendResponse;
            loseNextAmendResponse = false;
            boolean fail = failNextAmendBatch;
            failNextAmendBatch = false;
            for (int index = 0; index < request.orders().size(); index++) {
                var item = request.orders().get(index);
                if (fail && index == request.orders().size() - 1) {
                    results.add(
                            new com.surprising.trading.api.model.TradingApiModels
                                    .AmendOrderBatchItemResponse(
                                    index, false, "injected rejection", null));
                    continue;
                }
                var original =
                        openOrders.stream()
                                .filter(o -> o.orderId() == item.orderId())
                                .findFirst()
                                .orElseThrow();
                amend(item);
                var replacement =
                        openOrders.stream()
                                .filter(o -> item.newClientOrderId().equals(o.clientOrderId()))
                                .findFirst()
                                .orElseThrow();
                results.add(
                        new com.surprising.trading.api.model.TradingApiModels
                                .AmendOrderBatchItemResponse(
                                index,
                                true,
                                "ok",
                                new AmendOrderResponse(original, replacement, true, "amended")));
            }
            return terminal(
                    lose
                            ? null
                            : new com.surprising.trading.api.model.TradingApiModels
                                    .AmendOrderBatchResponse(
                                    results.size(),
                                    results.size() - (fail ? 1 : 0),
                                    fail ? 1 : 0,
                                    results));
        }

        public OrderResponse closePosition(ClosePositionRequest request) {
            throw new UnsupportedOperationException();
        }

        public OrderCommandReceipt cancel(CancelOrderRequest request) {
            cancelRequests.add(request);
            openOrders.removeIf(order -> order.orderId() == request.orderId());
            return terminal(
                    order(
                            request.orderId(),
                            request.userId(),
                            "canceled",
                            OrderSide.BUY,
                            1L,
                            0L,
                            OrderStatus.CANCELED));
        }

        public OrderCommandReceipt cancelBatch(BatchCancelOrdersRequest request) {
            if (cancelBatchCalls == 0)
                bidPlacesAtFirstCancel =
                        placeRequests.stream()
                                .filter(order -> order.side() == OrderSide.BUY)
                                .count();
            cancelBatchCalls++;
            List<OrderBatchItemResponse> results = new ArrayList<>();
            for (int i = 0; i < request.orders().size(); i++) {
                CancelOrderRequest cancelRequest = request.orders().get(i);
                cancelRequests.add(cancelRequest);
                boolean success = !failedCancelOrderIds.contains(cancelRequest.orderId());
                if (success) {
                    openOrders.removeIf(order -> order.orderId() == cancelRequest.orderId());
                }
                results.add(
                        new OrderBatchItemResponse(
                                i,
                                success,
                                success ? "completed" : "failed",
                                success
                                        ? order(
                                                cancelRequest.orderId(),
                                                cancelRequest.userId(),
                                                "canceled",
                                                OrderSide.BUY,
                                                1L,
                                                0L,
                                                OrderStatus.CANCELED)
                                        : null));
            }
            int succeeded = (int) results.stream().filter(OrderBatchItemResponse::success).count();
            liveCountsAfterCancel.add(openOrders.size());
            return terminal(
                    new OrderBatchResponse(
                            results.size(), succeeded, results.size() - succeeded, results));
        }

        private OrderCommandReceipt terminal(OrderCommandResult result) {
            UUID commandId =
                    UUID.nameUUIDFromBytes(("fake:" + result).getBytes(StandardCharsets.UTF_8));
            OrderCommandReceipt receipt =
                    new OrderCommandReceipt(
                            commandId,
                            "TERMINAL",
                            "NONE",
                            "completed",
                            OrderCommandReceipt.commandResultUrl(commandId),
                            List.of(),
                            result,
                            null);
            if (!jsonRoundTripReceipts) {
                return receipt;
            }
            try {
                return ORDER_OBJECT_MAPPER.readValue(
                        ORDER_OBJECT_MAPPER.writeValueAsString(receipt), OrderCommandReceipt.class);
            } catch (Exception ex) {
                throw new AssertionError("maker receipt JSON round-trip failed", ex);
            }
        }

        public OrderBatchResponse cancelOpen(CancelOpenOrdersRequest request) {
            throw new UnsupportedOperationException();
        }

        public CancelAllAfterResponse cancelAllAfter(CancelAllAfterRequest request) {
            throw new UnsupportedOperationException();
        }

        public AlgoOrderResponse placeAlgo(PlaceAlgoOrderRequest request) {
            throw new UnsupportedOperationException();
        }

        public AlgoOrderResponse cancelAlgo(CancelAlgoOrderRequest request) {
            throw new UnsupportedOperationException();
        }

        public AlgoOrderBatchResponse cancelOpenAlgo(CancelOpenAlgoOrdersRequest request) {
            throw new UnsupportedOperationException();
        }

        public AlgoOrderResponse getAlgo(long algoOrderId) {
            throw new UnsupportedOperationException();
        }

        public AlgoOrderQueryResponse openAlgoOrders(long userId, String instrumentId, int limit) {
            throw new UnsupportedOperationException();
        }

        public OrderResponse get(long orderId) {
            throw new UnsupportedOperationException();
        }

        public OrderResponse getByClientOrderId(long userId, String clientOrderId) {
            throw new UnsupportedOperationException();
        }

        public OrderQueryResponse openOrders(
                long userId, String instrumentId, int limit, String cursor) {
            openOrdersCalls++;
            if (nullOrderSnapshot) return null;
            return new OrderQueryResponse(openOrders.size(), openOrders);
        }
    }

    private static final class FakeMarketDataRpc {
        private final long bestBidTicks;
        private final long bestAskTicks;
        private final boolean ascendingDepth;
        private final Long bookAgeSeconds;

        private FakeMarketDataRpc(long bestBidTicks, long bestAskTicks) {
            this(bestBidTicks, bestAskTicks, false);
        }

        private FakeMarketDataRpc(long bestBidTicks, long bestAskTicks, boolean ascendingDepth) {
            this(bestBidTicks, bestAskTicks, ascendingDepth, null);
        }

        private FakeMarketDataRpc(
                long bestBidTicks, long bestAskTicks, boolean ascendingDepth, Long bookAgeSeconds) {
            this.bookAgeSeconds = bookAgeSeconds;
            this.ascendingDepth = ascendingDepth;
            this.bestBidTicks = bestBidTicks;
            this.bestAskTicks = bestAskTicks;
        }

        public OrderBookSnapshotResponse orderBook(String instrumentId, int depth) {
            Instant now =
                    bookAgeSeconds == null
                            ? Instant.parse("2026-01-01T00:00:00Z")
                            : Instant.now().minusSeconds(bookAgeSeconds);
            return new OrderBookSnapshotResponse(
                    instrumentId,
                    1L,
                    depth,
                    ascendingDepth
                            ? List.of(
                                    new OrderBookLevel(bestBidTicks - 1, 200L, 1L),
                                    new OrderBookLevel(bestBidTicks, 100L, 1L))
                            : List.of(new OrderBookLevel(bestBidTicks, 100L, 1L)),
                    List.of(new OrderBookLevel(bestAskTicks, 100L, 1L)),
                    now);
        }
    }

    private static final class FakeInstrumentRpc implements InstrumentRpcApi {
        private final long priceTickUnits;
        private final long quantityStepUnits;

        private FakeInstrumentRpc(long priceTickUnits) {
            this(priceTickUnits, 1L);
        }

        private FakeInstrumentRpc(long priceTickUnits, long quantityStepUnits) {
            this.priceTickUnits = priceTickUnits;
            this.quantityStepUnits = quantityStepUnits;
        }

        @Override
        public InstrumentResponse latest(int instrumentId, ProductLine productLine) {
            ProductLine effectiveProductLine =
                    productLine == null ? ProductLine.LINEAR_PERPETUAL : productLine;
            InstrumentType instrumentType =
                    switch (effectiveProductLine) {
                        case SPOT -> InstrumentType.SPOT;
                        case LINEAR_PERPETUAL, INVERSE_PERPETUAL -> InstrumentType.PERPETUAL;
                        case LINEAR_DELIVERY, INVERSE_DELIVERY -> InstrumentType.DELIVERY;
                        case OPTION -> InstrumentType.OPTION;
                    };
            ContractType contractType =
                    ContractType.valueOf(effectiveProductLine.contractTypeCode());
            Instant now = Instant.parse("2026-01-01T00:00:00Z");
            return new InstrumentResponse(
                    instrumentId,
                    3,
                    1,
                    1,
                    3,
                    "1",
                    1L,
                    instrumentType,
                    contractType,
                    "BTC",
                    "USDT",
                    "USDT",
                    1_000_000L,
                    "BTC",
                    priceTickUnits,
                    quantityStepUnits,
                    1L,
                    1_000_000L,
                    1L,
                    1_000_000_000_000L,
                    1L,
                    2,
                    0,
                    List.of("LIMIT"),
                    List.of("GTX"),
                    true,
                    true,
                    true,
                    100_000_000L,
                    10_000L,
                    5_000L,
                    -100L,
                    500L,
                    1_000_000_000L,
                    300_000L,
                    250_000_000L,
                    8,
                    100L,
                    3_000L,
                    -3_000L,
                    10_000_000L,
                    3,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    InstrumentStatus.TRADING,
                    now,
                    now,
                    now,
                    List.of(),
                    List.of());
        }

        @Override
        public com.surprising.instrument.api.model.InstrumentApiModels.InstrumentTradeEncoding
                tradeEncoding(ProductLine productLine, int instrumentId, long changeId) {
            throw new UnsupportedOperationException("maker never reads historical trade units");
        }

        @Override
        public InstrumentQueryResponse list(
                ProductLine productLine, InstrumentType type, InstrumentStatus status) {
            throw new UnsupportedOperationException();
        }

        @Override
        public InstrumentSnapshotResponse snapshot(ProductLine productLine) {
            return new InstrumentSnapshotResponse(productLine, 1L, List.of(latest(1, productLine)));
        }
    }
}
