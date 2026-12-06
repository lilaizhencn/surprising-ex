package com.surprising.aeron.service.core;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.matcher.OrderMatchingResult;
import com.surprising.aeron.service.order.BenchmarkMatchingAwait;
import com.surprising.product.api.ProductLine;
import exchange.core2.core.common.MatcherEventType;
import java.util.Arrays;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;

/** Measures the local perpetual path from maker submission through taker fill application. */
@Slf4j
public final class CorePerpetualEndToEndBenchmark {
    private static final String SYMBOL = "13";
    private static final long MAKER_USER_ID = 1001L;
    private static final long TAKER_USER_ID = 1002L;
    private static final long BALANCE_UNITS = 1_000_000_000_000L;
    private static final int DEFAULT_MAKER_DEPTH = 1;
    private static final int MAX_MAKER_DEPTH = 1_000;

    private CorePerpetualEndToEndBenchmark() {}

    public static void main(String[] args) {
        int cycles = positive(args, 0, 1_000);
        int warmupCycles = positive(args, 1, 100);
        int makerDepth = positive(args, 2, DEFAULT_MAKER_DEPTH);
        BaselineResult result = measure(cycles, warmupCycles, makerDepth);
        log.info(
                "{}",
                String.format(
                                java.util.Locale.ROOT,
                                "perpetualEndToEndBenchmark=PASS cycles=%d makerDepth=%d orders=%d"
                                        + " matchedQuantity=%d elapsedSeconds=%.3f"
                                        + " matchedCyclesPerSec=%.3f ordersPerSec=%.3f p50Micros=%d"
                                        + " p95Micros=%d p99Micros=%d maxMicros=%d"
                                        + " pendingMatching=%d%n",
                                result.cycles(),
                                result.makerDepth(),
                                result.finalizedOrders(),
                                result.matchedQuantity(),
                                result.elapsedNanos() / 1_000_000_000.0,
                                result.cycles() / (result.elapsedNanos() / 1_000_000_000.0),
                                result.finalizedOrders()
                                        / (result.elapsedNanos() / 1_000_000_000.0),
                                percentile(result.latenciesNanos(), .50),
                                percentile(result.latenciesNanos(), .95),
                                percentile(result.latenciesNanos(), .99),
                                percentile(result.latenciesNanos(), 1.0),
                                result.pendingMatching())
                        .stripTrailing());
    }

    public static BaselineResult measure(int cycles, int warmupCycles) {
        return measure(cycles, warmupCycles, DEFAULT_MAKER_DEPTH);
    }

    public static BaselineResult measure(int cycles, int warmupCycles, int makerDepth) {
        CoreGuards.rejectIf(cycles <= 0 || warmupCycles <= 0, "benchmark counts must be positive");
        CoreGuards.rejectIf(
                makerDepth <= 0 || makerDepth > MAX_MAKER_DEPTH,
                () -> "maker depth must be in [1, " + MAX_MAKER_DEPTH + "]");
        try (TradingCore state = new TradingCore(ProductLine.LINEAR_PERPETUAL)) {
            Sequences sequences = new Sequences();
            setup(state, sequences);
            run(state, sequences, warmupCycles, makerDepth, false);
            Result result = run(state, sequences, cycles, makerDepth, true);
            return new BaselineResult(
                    result.cycles(),
                    result.makerDepth(),
                    result.elapsedNanos(),
                    result.latencies(),
                    result.matchedQuantity(),
                    state.pendingMatching().size(),
                    state.completedOrderArchive().completedCount());
        }
    }

    private static void setup(TradingCore state, Sequences sequences) {
        apply(
                state,
                sequences,
                CoreMessageType.REGISTER_INSTRUMENT,
                CommandSource.OPERATIONS,
                0,
                TradingCommandCodec.encodeRegisterInstrument(
                        instrument(), ProductLine.LINEAR_PERPETUAL));
        apply(
                state,
                sequences,
                CoreMessageType.APPLY_MARK_PRICE,
                CommandSource.KAFKA_INPUT_BRIDGE,
                0,
                TradingCommandCodec.encodeApplyMarkPrice(
                        new ApplyMarkPriceCommand(SYMBOL, 1_000, 1, 1_000),
                        ProductLine.LINEAR_PERPETUAL));
        importFeePolicy(state, sequences, 1, MAKER_USER_ID);
        importFeePolicy(state, sequences, 2, TAKER_USER_ID);
        adjust(state, sequences, MAKER_USER_ID);
        adjust(state, sequences, TAKER_USER_ID);
    }

    private static void importFeePolicy(
            TradingCore state, Sequences sequences, long policyId, long userId) {
        apply(
                state,
                sequences,
                CoreMessageType.UPSERT_FEE_POLICY,
                CommandSource.OPERATIONS,
                userId,
                TradingCommandCodec.encodeUpsertFeePolicy(
                        new UpsertFeePolicyCommand(
                                policyId, 1, userId, SYMBOL, -10, 20, 4, true, 1, 0)));
    }

    private static void adjust(TradingCore state, Sequences sequences, long userId) {
        apply(
                state,
                sequences,
                CoreMessageType.ADJUST_BALANCE,
                CommandSource.GATEWAY,
                userId,
                TradingCommandCodec.encodeBalanceAdjustment(
                        new BalanceAdjustmentCommand("USDT", BALANCE_UNITS)));
    }

    private static Result run(
            TradingCore state, Sequences sequences, int cycles, int makerDepth, boolean measured) {
        long[] latencies =
                measured ? new long[Math.multiplyExact(cycles, makerDepth + 1)] : new long[0];
        long started = System.nanoTime();
        long matchedQuantity = 0;
        int latencyIndex = 0;
        for (int index = 0; index < cycles; index++) {
            boolean reverse = (sequences.orderId & 1L) != 0;
            CoreOrderSide makerSide = reverse ? CoreOrderSide.BUY : CoreOrderSide.SELL;
            CoreOrderSide takerSide = reverse ? CoreOrderSide.SELL : CoreOrderSide.BUY;
            for (int maker = 0; maker < makerDepth; maker++) {
                long commandStarted = System.nanoTime();
                placeAndComplete(
                        state, sequences, MAKER_USER_ID, makerSide, CoreTimeInForce.GTC, 1);
                if (measured) latencies[latencyIndex++] = System.nanoTime() - commandStarted;
            }
            long commandStarted = System.nanoTime();
            Completion taker =
                    placeAndComplete(
                            state,
                            sequences,
                            TAKER_USER_ID,
                            takerSide,
                            CoreTimeInForce.IOC,
                            makerDepth);
            matchedQuantity = Math.addExact(matchedQuantity, taker.matchedQuantity());
            if (measured) latencies[latencyIndex++] = System.nanoTime() - commandStarted;
        }
        return new Result(
                cycles, makerDepth, System.nanoTime() - started, latencies, matchedQuantity);
    }

    private static Completion placeAndComplete(
            TradingCore state,
            Sequences sequences,
            long userId,
            CoreOrderSide side,
            CoreTimeInForce timeInForce,
            long quantity) {
        long orderId = sequences.orderId++;
        CoreResponse accepted =
                apply(
                        state,
                        sequences,
                        CoreMessageType.PLACE_ORDER,
                        CommandSource.GATEWAY,
                        userId,
                        TradingCommandCodec.encodePlaceOrder(
                                order(orderId, side, timeInForce, quantity)));
        CoreGuards.rejectStateIf(
                accepted.status() != ResponseStatus.OK,
                () -> "place order was not accepted: " + accepted.status());
        long sequence = state.pendingMatching().firstSequence();
        CoreGuards.rejectStateIf(sequence == 0, "matching was not queued");
        OrderMatchingResult matching =
                BenchmarkMatchingAwait.awaitMatchingResult(state, sequence, 30_000_000_000L);
        CoreGuards.rejectStateIf(matching == null, "matching timed out");
        // The Matcher fact is borrowed until terminal retirement. Retain only the scalar result.
        long matchedQuantity = 0;
        var events = matching.matcherEvents();
        for (int index = 0; index < events.size(); index++) {
            var event = events.get(index);
            if (event.eventType() == MatcherEventType.TRADE)
                matchedQuantity = Math.addExact(matchedQuantity, event.size());
        }
        CoreResponse completed = null;
        long completionDeadline = System.nanoTime() + 30_000_000_000L;
        while (completed == null && System.nanoTime() < completionDeadline) {
            completed =
                    state.commits.completeMatching(
                            sequence, matching, 1_000L, sequences.clusterPosition++);
            if (completed == null) Thread.onSpinWait();
        }
        CoreGuards.rejectStateIf(
                completed == null || completed.status() != ResponseStatus.APPLIED,
                "matching was not applied");
        return new Completion(matchedQuantity);
    }

    private static CoreResponse apply(
            TradingCore state,
            Sequences sequences,
            CoreMessageType type,
            CommandSource source,
            long userId,
            byte[] payload) {
        long sourceSequence =
                switch (source) {
                    case OPERATIONS -> sequences.operationsSequence++;
                    case KAFKA_INPUT_BRIDGE -> sequences.kafkaSequence++;
                    default -> sequences.gatewaySequence++;
                };
        int sourceId =
                switch (source) {
                    case OPERATIONS -> 9;
                    case KAFKA_INPUT_BRIDGE -> 89;
                    default -> 7;
                };
        CoreMessage message =
                new CoreMessage(
                        CoreMessageHeader.command(
                                type,
                                UUID.randomUUID(),
                                ProductLine.LINEAR_PERPETUAL,
                                source,
                                sourceId,
                                sourceSequence,
                                userId,
                                1_000L,
                                sequences.clusterPosition++),
                        payload);
        CoreResponse response = state.apply(message);
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (state.directCommand.active()) {
            state.assertHealthy();
            response = state.directCommand.poll();
            CoreGuards.rejectStateIf(
                    System.nanoTime() >= deadline, () -> "direct command timed out: " + type);
            if (response == null) Thread.onSpinWait();
        }
        CoreGuards.rejectStateIf(response == null, () -> "command has no response: " + type);
        if (response.status() != ResponseStatus.APPLIED && response.status() != ResponseStatus.OK)
            throw new IllegalStateException(
                    "command rejected type=" + type + " status=" + response.status());
        return response;
    }

    private static PlaceOrderCommand order(
            long orderId, CoreOrderSide side, CoreTimeInForce timeInForce, long quantity) {
        return new PlaceOrderCommand(
                orderId,
                SYMBOL,
                side,
                1_000,
                quantity,
                false,
                CoreMarginMode.CROSS,
                CorePositionSide.NET,
                CoreOrderType.LIMIT,
                timeInForce,
                false,
                "perpetual-e2e-" + orderId);
    }

    private static RegisterInstrumentCommand instrument() {
        return new RegisterInstrumentCommand(
                SYMBOL,
                "BTC",
                "USDT",
                "USDT",
                1,
                1,
                1,
                new CoreInstrumentRiskLimits(
                        100_000,
                        (1_000_000_000_000L / (100_000)),
                        Long.MAX_VALUE,
                        0,
                        Long.MAX_VALUE,
                        java.util.List.of(
                                new CoreRiskLimitBracket(
                                        Long.MAX_VALUE,
                                        (1_000_000_000_000L / (100_000)),
                                        100_000,
                                        100_000))),
                0,
                0,
                0,
                -1,
                0);
    }

    private static int positive(String[] args, int index, int fallback) {
        int value = args.length > index ? Integer.parseInt(args[index]) : fallback;
        CoreGuards.rejectIf(value <= 0, "benchmark counts must be positive");
        return value;
    }

    private static long percentile(long[] values, double fraction) {
        long[] sorted = values.clone();
        Arrays.sort(sorted);
        int index = (int) Math.ceil(fraction * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))] / 1_000L;
    }

    private static final class Sequences {
        private long gatewaySequence = 1;
        private long operationsSequence = 1;
        private long kafkaSequence = 1;
        private long clusterPosition = 1;
        private long orderId = 1_000_000L;
    }

    private record Completion(long matchedQuantity) {}

    private record Result(
            int cycles,
            int makerDepth,
            long elapsedNanos,
            long[] latencies,
            long matchedQuantity) {}

    public record BaselineResult(
            int cycles,
            int makerDepth,
            long elapsedNanos,
            long[] latenciesNanos,
            long matchedQuantity,
            int pendingMatching,
            int terminalTombstones) {
        public BaselineResult {
            latenciesNanos = latenciesNanos.clone();
        }

        public long finalizedOrders() {
            return Math.multiplyExact((long) cycles, makerDepth + 1L);
        }

        @Override
        public long[] latenciesNanos() {
            return latenciesNanos.clone();
        }
    }
}
