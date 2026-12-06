package com.surprising.aeron.service.core;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.order.BenchmarkMatchingAwait;
import com.surprising.product.api.ProductLine;
import java.util.Arrays;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class CoreInMemoryBenchmark {
    private static final String SYMBOL = "13";
    private static final long USER_ID = 1001;
    private static final long BALANCE_UNITS = 1_000_000_000_000L;

    private CoreInMemoryBenchmark() {}

    public static void main(String[] args) {
        int orders = positive(args, 0, 100_000);
        int warmupOrders = positive(args, 1, 10_000);
        run(warmupOrders, false);
        Result result = run(orders, true);
        log.info(
                "{}",
                String.format(
                                java.util.Locale.ROOT,
                                "inMemoryCoreBenchmark=PASS orders=%d elapsedSeconds=%.3f"
                                    + " ordersPerSec=%.3f p50Micros=%d p95Micros=%d p99Micros=%d"
                                    + " maxMicros=%d%n",
                                result.orders(),
                                result.elapsedNanos() / 1_000_000_000.0,
                                result.orders() / (result.elapsedNanos() / 1_000_000_000.0),
                                percentile(result.latencies(), 0.50),
                                percentile(result.latencies(), 0.95),
                                percentile(result.latencies(), 0.99),
                                percentile(result.latencies(), 1.0))
                        .stripTrailing());
    }

    private static Result run(int orderCount, boolean measured) {
        try (TradingCore state = new TradingCore(ProductLine.SPOT)) {
            long gatewaySequence = 1;
            long operationsSequence = 1;
            applied(
                    state,
                    CoreMessageType.REGISTER_INSTRUMENT,
                    CommandSource.OPERATIONS,
                    operationsSequence++,
                    1,
                    TradingCommandCodec.encodeRegisterInstrument(instrument(), ProductLine.SPOT));
            applied(
                    state,
                    CoreMessageType.ADJUST_BALANCE,
                    CommandSource.GATEWAY,
                    gatewaySequence++,
                    2,
                    TradingCommandCodec.encodeBalanceAdjustment(
                            new BalanceAdjustmentCommand("USDT", BALANCE_UNITS)));
            long[] latencies = measured ? new long[orderCount] : new long[0];
            long started = System.nanoTime();
            for (int index = 0; index < orderCount; index++) {
                long orderId = 1_000_000L + index;
                long placeSequence = gatewaySequence++;
                long cancelSequence = gatewaySequence++;
                long operationStarted = System.nanoTime();
                applied(
                        state,
                        CoreMessageType.PLACE_ORDER,
                        CommandSource.GATEWAY,
                        placeSequence,
                        10L + index * 2,
                        TradingCommandCodec.encodePlaceOrder(place(orderId)));
                applied(
                        state,
                        CoreMessageType.CANCEL_ORDER,
                        CommandSource.GATEWAY,
                        cancelSequence,
                        11L + index * 2,
                        TradingCommandCodec.encodeCancelOrder(
                                new com.surprising.aeron.protocol.CancelOrderCommand(orderId)));
                if (measured) latencies[index] = System.nanoTime() - operationStarted;
            }
            return new Result(orderCount, System.nanoTime() - started, latencies);
        }
    }

    private static PlaceOrderCommand place(long orderId) {
        return new PlaceOrderCommand(
                orderId,
                SYMBOL,
                CoreOrderSide.BUY,
                1_000,
                1,
                false,
                CoreMarginMode.CROSS,
                CorePositionSide.NET,
                CoreOrderType.LIMIT,
                CoreTimeInForce.GTC,
                false,
                "bench-" + orderId);
    }

    private static RegisterInstrumentCommand instrument() {
        return new RegisterInstrumentCommand(
                SYMBOL, "BTC", "USDT", "USDT", 1, 1, 1, null, 0, 0, 0, -1, 0);
    }

    private static void applied(
            TradingCore state,
            CoreMessageType type,
            CommandSource source,
            long sourceSequence,
            long correlationId,
            byte[] payload) {
        CoreMessage message =
                new CoreMessage(
                        CoreMessageHeader.command(
                                type,
                                UUID.randomUUID(),
                                ProductLine.SPOT,
                                source,
                                source == CommandSource.OPERATIONS ? 9 : 7,
                                sourceSequence,
                                USER_ID,
                                1_000,
                                correlationId),
                        payload);
        int pendingBefore = state.pendingMatching().size();
        CoreResponse initial = state.apply(message);
        long directDeadline = System.nanoTime() + 30_000_000_000L;
        while (state.directCommand.active()) {
            state.assertHealthy();
            initial = state.directCommand.poll();
            CoreGuards.rejectStateIf(
                    System.nanoTime() >= directDeadline, () -> "direct command timed out: " + type);
            if (initial == null) Thread.onSpinWait();
        }
        ResponseStatus status = initial.status();
        CoreGuards.rejectStateIf(
                status != ResponseStatus.APPLIED && status != ResponseStatus.OK,
                () -> "benchmark command rejected type=" + type);
        while (state.pendingMatching().size() > pendingBefore) {
            long sequence = state.pendingMatching().firstSequence();
            long deadline = System.nanoTime() + 30_000_000_000L;
            com.surprising.aeron.service.matcher.OrderMatchingResult matching =
                    BenchmarkMatchingAwait.awaitMatchingResult(state, sequence, 30_000_000_000L);
            CoreGuards.rejectStateIf(matching == null, "benchmark matching timed out");
            CoreResponse completed = null;
            while (completed == null && System.nanoTime() < deadline) {
                completed =
                        state.commits.completeMatching(
                                sequence,
                                matching,
                                message.header().submittedAtEpochMillis(),
                                sequence);
                if (completed == null) Thread.onSpinWait();
            }
            CoreGuards.rejectStateIf(completed == null, "benchmark matching completion lost");
        }
    }

    private static int positive(String[] args, int index, int fallback) {
        int value = args.length > index ? Integer.parseInt(args[index]) : fallback;
        CoreGuards.rejectIf(value <= 0, "benchmark counts must be positive");
        return value;
    }

    private static long percentile(long[] values, double fraction) {
        if (values.length == 0) return 0;
        long[] sorted = values.clone();
        Arrays.sort(sorted);
        int index = (int) Math.ceil(fraction * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))] / 1_000L;
    }

    private record Result(int orders, long elapsedNanos, long[] latencies) {}
}
