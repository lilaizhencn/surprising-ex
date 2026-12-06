package com.surprising.aeron.service.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * 六条产品线全覆盖纯同步直调 Core 集成测试： 逐条验证 SPOT / LINEAR_PERPETUAL / INVERSE_PERPETUAL / LINEAR_DELIVERY /
 * INVERSE_DELIVERY / OPTION 的合约注册、标记价、入金、真实撮合、批量下单/撤单、资金守恒（fundsDiff == 0）及快照恢复一致性。
 */
class SyncCorePipelineIntegrationTest {
    private static CoreMessage cmd(
            ProductLine line, CoreMessageType type, long seq, long userId, byte[] payload) {
        return new CoreMessage(
                CoreMessageHeader.command(
                        type,
                        UUID.randomUUID(),
                        line,
                        CommandSource.GATEWAY,
                        1,
                        seq,
                        userId,
                        10_000 + seq,
                        0),
                payload);
    }

    private static CoreResponse run(TradingCore core, CoreMessage msg, long seq) {
        return CoreTestCompletion.applyAsynchronously(core, msg, 10_000 + seq, seq);
    }

    private static RegisterInstrumentCommand instrumentFor(ProductLine line) {
        CoreInstrumentRiskLimits limits =
                line == ProductLine.SPOT
                        ? null
                        : new CoreInstrumentRiskLimits(
                                100_000,
                                10_000_000,
                                Long.MAX_VALUE,
                                0,
                                Long.MAX_VALUE,
                                List.of(
                                        new CoreRiskLimitBracket(
                                                Long.MAX_VALUE, 10_000_000, 100_000, 50_000)));
        return switch (line) {
            case SPOT ->
                    new RegisterInstrumentCommand(
                            "1", "BTC", "USDT", "USDT", 1, 1, 1, null, 0, 0, 0, -1, 0);
            case LINEAR_PERPETUAL ->
                    new RegisterInstrumentCommand(
                            "1", "BTC", "USDT", "USDT", 1, 1, 1, limits, 0, 0, 0, -1, 0);
            case INVERSE_PERPETUAL ->
                    new RegisterInstrumentCommand(
                            "1", "BTC", "USD", "BTC", 100, 1, 10_000, limits, 0, 0, 0, -1, 0);
            case LINEAR_DELIVERY ->
                    new RegisterInstrumentCommand(
                            "1",
                            "BTC",
                            "USDT",
                            "USDT",
                            1,
                            1,
                            1,
                            limits,
                            0,
                            0,
                            2_000_000_000_000L,
                            -1,
                            0);
            case INVERSE_DELIVERY ->
                    new RegisterInstrumentCommand(
                            "1",
                            "BTC",
                            "USD",
                            "BTC",
                            100,
                            1,
                            10_000,
                            limits,
                            0,
                            0,
                            2_000_000_000_000L,
                            -1,
                            0);
            case OPTION ->
                    new RegisterInstrumentCommand(
                            "1",
                            "BTC",
                            "USDT",
                            "USDT",
                            1,
                            1,
                            1,
                            limits,
                            0,
                            0,
                            2_000_000_000_000L,
                            0,
                            100);
        };
    }

    private static long totalAsset(
            com.surprising.aeron.service.snapshot.state.TradingCoreState state, String asset) {
        long users =
                state.users().values().stream()
                        .mapToLong(u ->
                                u.balances().containsKey(asset)
                                        ? u.balances().get(asset).availableUnits()
                                                + u.balances().get(asset).lockedUnits()
                                        : 0L)
                        .sum();
        return users + state.treasuryState().feeBalances().getOrDefault(asset, 0L);
    }

    @ParameterizedTest
    @EnumSource(ProductLine.class)
    void allSixProductLinesDirectSyncMatchBatchCancelAndSnapshotRecoveryConserveFunds(
            ProductLine line) {
        try (var core = new TradingCore(line)) {
            core.activate();
            long seq = 1;
            var inst = instrumentFor(line);
            assertThat(
                            run(
                                            core,
                                            cmd(
                                                    line,
                                                    CoreMessageType.REGISTER_INSTRUMENT,
                                                    seq,
                                                    0,
                                                    TradingCommandCodec.encodeRegisterInstrument(
                                                            inst, line)),
                                            seq++)
                                    .status())
                    .isEqualTo(ResponseStatus.APPLIED);

            if (line.isDerivative()) {
                var markCmd =
                        line == ProductLine.OPTION
                                ? new ApplyMarkPriceCommand("1", 100, 100, 100, 1, 10_000 + seq, 0)
                                : new ApplyMarkPriceCommand("1", 100, 1, 10_000 + seq);
                var markMsg =
                        new CoreMessage(
                                CoreMessageHeader.command(
                                        CoreMessageType.APPLY_MARK_PRICE,
                                        UUID.randomUUID(),
                                        line,
                                        CommandSource.OPERATIONS,
                                        1,
                                        seq,
                                        0,
                                        10_000 + seq,
                                        0),
                                TradingCommandCodec.encodeApplyMarkPrice(markCmd, line));
                assertThat(run(core, markMsg, seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            }

            String settle = inst.settleAsset();
            long deposit = 100_000_000L;
            if (line == ProductLine.SPOT) {
                assertThat(
                                run(
                                                core,
                                                cmd(
                                                        line,
                                                        CoreMessageType.ADJUST_BALANCE,
                                                        seq,
                                                        1001,
                                                        TradingCommandCodec.encodeBalanceAdjustment(
                                                                new BalanceAdjustmentCommand(
                                                                        "USDT", deposit))),
                                                seq++)
                                        .status())
                        .isEqualTo(ResponseStatus.APPLIED);
                assertThat(
                                run(
                                                core,
                                                cmd(
                                                        line,
                                                        CoreMessageType.ADJUST_BALANCE,
                                                        seq,
                                                        1002,
                                                        TradingCommandCodec.encodeBalanceAdjustment(
                                                                new BalanceAdjustmentCommand(
                                                                        "BTC", 1_000L))),
                                                seq++)
                                        .status())
                        .isEqualTo(ResponseStatus.APPLIED);
            } else {
                assertThat(
                                run(
                                                core,
                                                cmd(
                                                        line,
                                                        CoreMessageType.ADJUST_BALANCE,
                                                        seq,
                                                        1001,
                                                        TradingCommandCodec.encodeBalanceAdjustment(
                                                                new BalanceAdjustmentCommand(
                                                                        settle, deposit))),
                                                seq++)
                                        .status())
                        .isEqualTo(ResponseStatus.APPLIED);
                assertThat(
                                run(
                                                core,
                                                cmd(
                                                        line,
                                                        CoreMessageType.ADJUST_BALANCE,
                                                        seq,
                                                        1002,
                                                        TradingCommandCodec.encodeBalanceAdjustment(
                                                                new BalanceAdjustmentCommand(
                                                                        settle, deposit))),
                                                seq++)
                                        .status())
                        .isEqualTo(ResponseStatus.APPLIED);
            }

            // Real matching trade: 1002 sells 2 @ 100, 1001 buys 2 @ 100
            var sell =
                    new PlaceOrderCommand(
                            101,
                            "1",
                            CoreOrderSide.SELL,
                            100,
                            2,
                            false,
                            CoreMarginMode.CROSS,
                            CorePositionSide.NET,
                            CoreOrderType.LIMIT,
                            CoreTimeInForce.GTC,
                            false,
                            "s1");
            var buy =
                    new PlaceOrderCommand(
                            102,
                            "1",
                            CoreOrderSide.BUY,
                            100,
                            2,
                            false,
                            CoreMarginMode.CROSS,
                            CorePositionSide.NET,
                            CoreOrderType.LIMIT,
                            CoreTimeInForce.GTC,
                            false,
                            "b1");
            var sellResp =
                    run(
                            core,
                            cmd(
                                    line,
                                    CoreMessageType.PLACE_ORDER,
                                    seq,
                                    1002,
                                    TradingCommandCodec.encodePlaceOrder(sell)),
                            seq++);
            assertThat(sellResp.status())
                    .as("%s sell code=%s", line, sellResp.resultCode())
                    .isEqualTo(ResponseStatus.APPLIED);
            var buyResp =
                    run(
                            core,
                            cmd(
                                    line,
                                    CoreMessageType.PLACE_ORDER,
                                    seq,
                                    1001,
                                    TradingCommandCodec.encodePlaceOrder(buy)),
                            seq++);
            assertThat(buyResp.status())
                    .as("%s buy code=%s", line, buyResp.resultCode())
                    .isEqualTo(ResponseStatus.APPLIED);

            // Batch place + batch cancel
            var batchPlace =
                    new PlaceOrderBatchCommand(
                            List.of(
                                    new PlaceOrderCommand(
                                            201,
                                            "1",
                                            CoreOrderSide.BUY,
                                            90,
                                            1,
                                            false,
                                            CoreMarginMode.CROSS,
                                            CorePositionSide.NET,
                                            CoreOrderType.LIMIT,
                                            CoreTimeInForce.GTC,
                                            false,
                                            "bp1"),
                                    new PlaceOrderCommand(
                                            202,
                                            "1",
                                            CoreOrderSide.BUY,
                                            85,
                                            1,
                                            false,
                                            CoreMarginMode.CROSS,
                                            CorePositionSide.NET,
                                            CoreOrderType.LIMIT,
                                            CoreTimeInForce.GTC,
                                            false,
                                            "bp2")));
            assertThat(
                            run(
                                            core,
                                            cmd(
                                                    line,
                                                    CoreMessageType.PLACE_ORDER_BATCH,
                                                    seq,
                                                    1001,
                                                    TradingOrderBatchCodec.encodePlaceOrderBatch(
                                                            batchPlace)),
                                            seq++)
                                    .status())
                    .isEqualTo(ResponseStatus.APPLIED);
            var batchCancel =
                    new CancelOrderBatchCommand(
                            List.of(new CancelOrderCommand(201), new CancelOrderCommand(202)));
            assertThat(
                            run(
                                            core,
                                            cmd(
                                                    line,
                                                    CoreMessageType.CANCEL_ORDER_BATCH,
                                                    seq,
                                                    1001,
                                                    TradingOrderBatchCodec.encodeCancelOrderBatch(
                                                            batchCancel)),
                                            seq++)
                                    .status())
                    .isEqualTo(ResponseStatus.APPLIED);

            // Strict funds conservation (fundsDiff == 0)
            var state = core.tradingState();
            assertThat(state.orders()).isEmpty();
            if (line == ProductLine.SPOT) {
                assertThat(totalAsset(state, "USDT")).isEqualTo(deposit);
                assertThat(totalAsset(state, "BTC")).isEqualTo(1_000L);
            } else {
                assertThat(totalAsset(state, settle)).isEqualTo(deposit * 2);
            }

            // Snapshot & restore parity
            byte[] snap = core.snapshot(1);
            try (var restored = TradingCore.fromSnapshot(line, snap)) {
                assertThat(restored.tradingState().businessStateHash())
                        .isEqualTo(state.businessStateHash());
                assertThat(restored.tradingState()).isEqualTo(state);
            }
        }
    }
}
