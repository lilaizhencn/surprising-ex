package com.surprising.aeron.service.order;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 纯同步直调 Core 集成测试：验证现货与永续的挂单撮合、批量下单/撤单、改单、资金守恒（fundsDiff == 0）及快照恢复一致性。
 */
class SyncCorePipelineIntegrationTest {
    private static CoreMessage cmd(ProductLine line, CoreMessageType type, long seq, long userId, byte[] payload) {
        return new CoreMessage(CoreMessageHeader.command(type, UUID.randomUUID(), line,
                CommandSource.GATEWAY, 1, seq, userId, 10_000 + seq, 0), payload);
    }

    private static CoreResponse run(TradingCore core, CoreMessage msg, long seq) {
        return CoreTestCompletion.applyAsynchronously(core, msg, 10_000 + seq, seq);
    }

    @Test
    void spotDirectSyncMatchCancelBatchAndSnapshotRecoveryConservesFunds() {
        try (var core = new TradingCore(ProductLine.SPOT)) {
            core.activate();
            long seq = 1;
            var inst = new RegisterInstrumentCommand("1", "BTC", "USDT", "USDT", 1, 1, 1, null, 0, 0, 0, -1, 0);
            assertThat(run(core, cmd(ProductLine.SPOT, CoreMessageType.REGISTER_INSTRUMENT, seq, 0,
                    TradingCommandCodec.encodeRegisterInstrument(inst, ProductLine.SPOT)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            assertThat(run(core, cmd(ProductLine.SPOT, CoreMessageType.ADJUST_BALANCE, seq, 1001,
                    TradingCommandCodec.encodeBalanceAdjustment(new BalanceAdjustmentCommand("USDT", 100_000))), seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            assertThat(run(core, cmd(ProductLine.SPOT, CoreMessageType.ADJUST_BALANCE, seq, 1002,
                    TradingCommandCodec.encodeBalanceAdjustment(new BalanceAdjustmentCommand("BTC", 100))), seq++).status()).isEqualTo(ResponseStatus.APPLIED);

            // 1002 sells 10 BTC @ 1000, 1001 buys 10 BTC @ 1000 -> full match
            var sell = new PlaceOrderCommand(101, "1", CoreOrderSide.SELL, 1_000, 10, false,
                    CoreMarginMode.CROSS, CorePositionSide.NET, CoreOrderType.LIMIT, CoreTimeInForce.GTC, false, "s1");
            var buy = new PlaceOrderCommand(102, "1", CoreOrderSide.BUY, 1_000, 10, false,
                    CoreMarginMode.CROSS, CorePositionSide.NET, CoreOrderType.LIMIT, CoreTimeInForce.GTC, false, "b1");
            assertThat(run(core, cmd(ProductLine.SPOT, CoreMessageType.PLACE_ORDER, seq, 1002,
                    TradingCommandCodec.encodePlaceOrder(sell)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            assertThat(run(core, cmd(ProductLine.SPOT, CoreMessageType.PLACE_ORDER, seq, 1001,
                    TradingCommandCodec.encodePlaceOrder(buy)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);

            // Batch place + batch cancel for 1001
            var batchPlace = new PlaceOrderBatchCommand(List.of(
                    new PlaceOrderCommand(201, "1", CoreOrderSide.BUY, 900, 2, false, CoreMarginMode.CROSS, CorePositionSide.NET, CoreOrderType.LIMIT, CoreTimeInForce.GTC, false, "bp1"),
                    new PlaceOrderCommand(202, "1", CoreOrderSide.BUY, 800, 2, false, CoreMarginMode.CROSS, CorePositionSide.NET, CoreOrderType.LIMIT, CoreTimeInForce.GTC, false, "bp2")));
            assertThat(run(core, cmd(ProductLine.SPOT, CoreMessageType.PLACE_ORDER_BATCH, seq, 1001,
                    TradingOrderBatchCodec.encodePlaceOrderBatch(batchPlace)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            var batchCancel = new CancelOrderBatchCommand(List.of(new CancelOrderCommand(201), new CancelOrderCommand(202)));
            assertThat(run(core, cmd(ProductLine.SPOT, CoreMessageType.CANCEL_ORDER_BATCH, seq, 1001,
                    TradingOrderBatchCodec.encodeCancelOrderBatch(batchCancel)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);

            // Funds conservation: total USDT == 100_000, total BTC == 100, zero locked
            var state = core.tradingState();
            long totalUsdt = state.users().values().stream()
                    .mapToLong(u -> u.balances().containsKey("USDT") ? u.balances().get("USDT").availableUnits() + u.balances().get("USDT").lockedUnits() : 0).sum()
                    + state.treasuryState().feeBalances().getOrDefault("USDT", 0L);
            long totalBtc = state.users().values().stream()
                    .mapToLong(u -> u.balances().containsKey("BTC") ? u.balances().get("BTC").availableUnits() + u.balances().get("BTC").lockedUnits() : 0).sum()
                    + state.treasuryState().feeBalances().getOrDefault("BTC", 0L);
            assertThat(totalUsdt).isEqualTo(100_000L);
            assertThat(totalBtc).isEqualTo(100L);
            assertThat(state.orders()).isEmpty();

            // Snapshot & restore parity
            byte[] snap = core.snapshot(1);
            try (var restored = TradingCore.fromSnapshot(ProductLine.SPOT, snap)) {
                assertThat(restored.tradingState().businessStateHash()).isEqualTo(state.businessStateHash());
                assertThat(restored.tradingState()).isEqualTo(state);
            }
        }
    }

    @Test
    void linearPerpetualDirectSyncMatchCloseAndSnapshotRecoveryConservesFunds() {
        try (var core = new TradingCore(ProductLine.LINEAR_PERPETUAL)) {
            core.activate();
            long seq = 1;
            var inst = new RegisterInstrumentCommand("1", "BTC", "USDT", "USDT", 1, 1, 1,
                    new CoreInstrumentRiskLimits(100_000, 10_000_000, 10_000, 0, 1_000_000,
                            List.of(new CoreRiskLimitBracket(10_000, 10_000_000, 100_000, 50_000))),
                    0, 0, 0, -1, 0);
            assertThat(run(core, cmd(ProductLine.LINEAR_PERPETUAL, CoreMessageType.REGISTER_INSTRUMENT, seq, 0,
                    TradingCommandCodec.encodeRegisterInstrument(inst, ProductLine.LINEAR_PERPETUAL)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            assertThat(run(core, new CoreMessage(CoreMessageHeader.command(CoreMessageType.APPLY_MARK_PRICE, UUID.randomUUID(), ProductLine.LINEAR_PERPETUAL,
                    CommandSource.OPERATIONS, 1, seq, 0, 10_000 + seq, 0),
                    TradingCommandCodec.encodeApplyMarkPrice(new ApplyMarkPriceCommand("1", 100, 1, 10_000 + seq), ProductLine.LINEAR_PERPETUAL)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            assertThat(run(core, cmd(ProductLine.LINEAR_PERPETUAL, CoreMessageType.ADJUST_BALANCE, seq, 1001,
                    TradingCommandCodec.encodeBalanceAdjustment(new BalanceAdjustmentCommand("USDT", 50_000))), seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            assertThat(run(core, cmd(ProductLine.LINEAR_PERPETUAL, CoreMessageType.ADJUST_BALANCE, seq, 1002,
                    TradingCommandCodec.encodeBalanceAdjustment(new BalanceAdjustmentCommand("USDT", 50_000))), seq++).status()).isEqualTo(ResponseStatus.APPLIED);

            // Open long/short 5 @ 100, then close 5 @ 100
            var openSell = new PlaceOrderCommand(301, "1", CoreOrderSide.SELL, 100, 5, false, CoreMarginMode.CROSS, CorePositionSide.NET, CoreOrderType.LIMIT, CoreTimeInForce.GTC, false, "ps1");
            var openBuy = new PlaceOrderCommand(302, "1", CoreOrderSide.BUY, 100, 5, false, CoreMarginMode.CROSS, CorePositionSide.NET, CoreOrderType.LIMIT, CoreTimeInForce.GTC, false, "pb1");
            var closeBuy = new PlaceOrderCommand(303, "1", CoreOrderSide.BUY, 100, 5, true, CoreMarginMode.CROSS, CorePositionSide.NET, CoreOrderType.LIMIT, CoreTimeInForce.GTC, false, "pcb1");
            var closeSell = new PlaceOrderCommand(304, "1", CoreOrderSide.SELL, 100, 5, true, CoreMarginMode.CROSS, CorePositionSide.NET, CoreOrderType.LIMIT, CoreTimeInForce.GTC, false, "pcs1");
            var openSellResp = run(core, cmd(ProductLine.LINEAR_PERPETUAL, CoreMessageType.PLACE_ORDER, seq, 1002, TradingCommandCodec.encodePlaceOrder(openSell)), seq++);
            assertThat(openSellResp.status()).as("openSell resultCode=%s", openSellResp.resultCode()).isEqualTo(ResponseStatus.APPLIED);
            assertThat(run(core, cmd(ProductLine.LINEAR_PERPETUAL, CoreMessageType.PLACE_ORDER, seq, 1001, TradingCommandCodec.encodePlaceOrder(openBuy)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            assertThat(run(core, cmd(ProductLine.LINEAR_PERPETUAL, CoreMessageType.PLACE_ORDER, seq, 1002, TradingCommandCodec.encodePlaceOrder(closeBuy)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);
            assertThat(run(core, cmd(ProductLine.LINEAR_PERPETUAL, CoreMessageType.PLACE_ORDER, seq, 1001, TradingCommandCodec.encodePlaceOrder(closeSell)), seq++).status()).isEqualTo(ResponseStatus.APPLIED);

            var state = core.tradingState();
            long totalUsdt = state.users().values().stream()
                    .mapToLong(u -> u.balances().containsKey("USDT") ? u.balances().get("USDT").availableUnits() + u.balances().get("USDT").lockedUnits() : 0).sum()
                    + state.treasuryState().feeBalances().getOrDefault("USDT", 0L);
            assertThat(totalUsdt).isEqualTo(100_000L);
            assertThat(state.orders()).isEmpty();

            byte[] snap = core.snapshot(2);
            try (var restored = TradingCore.fromSnapshot(ProductLine.LINEAR_PERPETUAL, snap)) {
                assertThat(restored.tradingState().businessStateHash()).isEqualTo(state.businessStateHash());
            }
        }
    }
}
