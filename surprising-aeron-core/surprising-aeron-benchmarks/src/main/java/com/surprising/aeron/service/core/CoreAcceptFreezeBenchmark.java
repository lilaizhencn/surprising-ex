package com.surprising.aeron.service.core;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class CoreAcceptFreezeBenchmark {
    private static final String SYMBOL = "1";
    private static final long USER_ID = 1001L;
    private static final long BALANCE_UNITS = 1_000_000_000_000L;

    private CoreAcceptFreezeBenchmark() {}

    public static void main(String[] args) {
        int orders = positive(args, 0, 100_000);
        int warmup = positive(args, 1, 10_000);
        try (TradingCore state = new TradingCore(ProductLine.LINEAR_PERPETUAL)) {
            long gatewaySequence = 1;
            long operationsSequence = 1;
            long kafkaSequence = 1;
            apply(
                    state,
                    CoreMessageType.REGISTER_INSTRUMENT,
                    CommandSource.OPERATIONS,
                    operationsSequence++,
                    1,
                    TradingCommandCodec.encodeRegisterInstrument(
                            instrument(), ProductLine.LINEAR_PERPETUAL));
            apply(
                    state,
                    CoreMessageType.APPLY_MARK_PRICE,
                    CommandSource.KAFKA_INPUT_BRIDGE,
                    kafkaSequence++,
                    2,
                    TradingCommandCodec.encodeApplyMarkPrice(
                            new ApplyMarkPriceCommand(SYMBOL, 1_000, 1, 1_000),
                            ProductLine.LINEAR_PERPETUAL));
            apply(
                    state,
                    CoreMessageType.ADJUST_BALANCE,
                    CommandSource.GATEWAY,
                    gatewaySequence++,
                    2,
                    TradingCommandCodec.encodeBalanceAdjustment(
                            new com.surprising.aeron.protocol.CoreProtocolModels
                                    .BalanceAdjustmentCommand("USDT", BALANCE_UNITS)));
            for (int index = 0; index < warmup; index++) {
                apply(
                        state,
                        CoreMessageType.PLACE_ORDER,
                        CommandSource.GATEWAY,
                        gatewaySequence++,
                        10L + index,
                        TradingCommandCodec.encodePlaceOrder(place(1_000_000L + index)));
            }
            long started = System.nanoTime();
            for (int index = 0; index < orders; index++) {
                CoreResponse response =
                        apply(
                                state,
                                CoreMessageType.PLACE_ORDER,
                                CommandSource.GATEWAY,
                                gatewaySequence++,
                                1_000_000L + index,
                                TradingCommandCodec.encodePlaceOrder(place(10_000_000L + index)));
                CoreGuards.rejectStateIf(
                        response.status() != ResponseStatus.OK,
                        () -> "order was not accepted: " + response.status());
            }
            long elapsed = System.nanoTime() - started;
            log.info(
                    "{}",
                    String.format(
                                    java.util.Locale.ROOT,
                                    "coreAcceptFreezeBenchmark=PASS productLine=%s orders=%d"
                                            + " elapsedSeconds=%.3f acceptedPerSec=%.3f"
                                            + " pendingMatching=%d%n",
                                    ProductLine.LINEAR_PERPETUAL,
                                    orders,
                                    elapsed / 1_000_000_000.0,
                                    orders / (elapsed / 1_000_000_000.0),
                                    state.pendingMatching().size())
                            .stripTrailing());
        }
    }

    private static CoreResponse apply(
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
                                ProductLine.LINEAR_PERPETUAL,
                                source,
                                source == CommandSource.OPERATIONS
                                        ? 9
                                        : source == CommandSource.KAFKA_INPUT_BRIDGE ? 89 : 7,
                                sourceSequence,
                                source == CommandSource.OPERATIONS ? 0 : USER_ID,
                                1_000,
                                correlationId),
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
        if (response.status() != ResponseStatus.APPLIED && response.status() != ResponseStatus.OK)
            throw new IllegalStateException(
                    "command rejected type=" + type + " status=" + response.status());
        return response;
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
                CoreTimeInForce.IOC,
                false,
                "accept-freeze-" + orderId);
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
}
