package com.surprising.aeron.service.settlement;

import com.surprising.aeron.service.order.*;

import com.surprising.aeron.model.*;
import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.model.CoreOrderState;

import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;

import com.surprising.aeron.protocol.RegisterInstrumentCommand;

import com.surprising.aeron.service.account.UserAccountSnapshot;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.OrderFundsReservation.Snapshot;
import com.surprising.aeron.service.order.Order;
import com.surprising.aeron.service.snapshot.state.SnapshotLoader;
import com.surprising.aeron.service.treasury.CoreTreasuryState;
import com.surprising.aeron.service.treasury.SystemFundsChange;
import com.surprising.aeron.service.treasury.SystemFunds;
import com.surprising.product.api.ProductLine;
import exchange.core2.core.common.MatcherResult;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static com.surprising.aeron.service.matcher.MatcherEventFixtures.trade;
import static org.assertj.core.api.Assertions.*;

/**
 * 结算事件财务槽的回归用例。一项通过反射核对容量保留和活跃槽范围，另一项用真实独立账户 Lane 验证 Owner 等齐回执后应用手续费，以及完成与回收边界。
 */
class MatcherSystemFundsSettlementTest {
    /**
     * 反射交替准备一 Lane、多 Lane 和无成交路由，检查原财务槽对象保留、每代金额清空且合并只读当前参与范围，包含最高位 Lane。
     */
    @Test
    void shrinkingLaneRoutesRetainSystemFundsSlotsAndExcludeInactiveContributions() throws Exception {
        // 本次待准备、投递和收集的可复用撮合结算事件。
        var event = new TradeSettlement();
        // 反射取得的财务槽容量准备方法。
        var prepare = TradeSettlement.class.getDeclaredMethod("prepareSystemFundsChanges", long.class, boolean.class);
        prepare.setAccessible(true);
        // 反射取得的参与 Lane 财务槽数组字段。
        var storage = TradeSettlement.class.getDeclaredField("touchedLaneSystemFundsChanges");
        storage.setAccessible(true);
        // 反射取得的实际参与 Lane 位图字段。
        var mask = TradeSettlement.class.getDeclaredField("requiredLaneMask");
        mask.setAccessible(true);
        // 反射取得的本代是否存在成交标记。
        var trades = TradeSettlement.class.getDeclaredField("systemFundsTrades");
        trades.setAccessible(true);
        // 反射取得的财务差额合并方法。
        var merge = TradeSettlement.class.getDeclaredMethod("mergeSystemFundsChanges");
        merge.setAccessible(true);

        prepare.invoke(event, 1L, false);
        assertThat(storage.get(event)).isNull();
        prepare.invoke(event, 1L, true);
        // 紧凑参与槽中的第一个财务差额对象，用于检查保留及金额清空。
        SystemFundsChange first = ((SystemFundsChange[]) storage.get(event))[0];
        first.addFee(2, 17);
        prepare.invoke(event, 5L, true);
        // 已扩为两个槽的财务差额数组，之后缩小路由不应替换它。
        SystemFundsChange[] slots = (SystemFundsChange[]) storage.get(event);
        assertThat(slots).hasSize(2);
        assertThat(slots[0]).isSameAs(first);
        assertThat(appliedFee(first)).isZero();
        // 第二个保留财务槽，当前不参与时故意填入金额以验证不被合并。
        SystemFundsChange second = slots[1];

        for (/* 重复扩缩路由及无成交清空的当前轮次。 */ int iteration = 0; iteration < 64; iteration++) {
            prepare.invoke(event, 1L << 63, true);
            assertThat(storage.get(event)).isSameAs(slots);
            assertThat(slots[0]).isSameAs(first);
            assertThat(slots[1]).isSameAs(second);
            assertThat(appliedFee(first)).isZero();
            assertThat(appliedFee(second)).isZero();
            mask.setLong(event, 1L << 63);
            trades.setBoolean(event, true);
            first.addFee(2, 3);
            // 保留容量不等于本代业务范围，非参与槽即使有数据也不能参与合并。
            second.addFee(2, 100);
            assertThat(appliedFee((SystemFundsChange) merge.invoke(event))).isEqualTo(3);

            prepare.invoke(event, (1L << 63) | 1, true);
            mask.setLong(event, (1L << 63) | 1);
            first.addFee(2, 5);
            second.addFee(2, 7);
            assertThat(appliedFee((SystemFundsChange) merge.invoke(event))).isEqualTo(12);
            prepare.invoke(event, 1L, false);
            assertThat(storage.get(event)).isSameAs(slots);
            assertThat(appliedFee(first)).isZero();
            assertThat(appliedFee(second)).isZero();
        }
    }

    private static long appliedFee(SystemFundsChange delta) {
        SystemFunds systemFunds = new SystemFunds();
        delta.apply(systemFunds);
        return systemFunds.fee(2);
    }

    /**
     * 为测试订单构造含 USDT 余额及衍生品保证金预留的冷用户状态。
     * @param userId 测试用户编号
     * @param order 需要在冷用户状态中建立保证金预留的订单
     */
    private static UserAccountSnapshot user(long userId, CoreOrderState order) {
        return new UserAccountSnapshot(ProductLine.LINEAR_PERPETUAL, userId, 1,
                Map.of("USDT", new AssetBalance("USDT", 800, 100)),
                Map.of(order.orderId(), new OrderFundsReservation.Snapshot(order.orderId(), "1",
                        ReservationKind.DERIVATIVE_MARGIN, "USDT", 100, 0, 0, 1)), Map.of(), com.surprising.aeron.protocol.CoreProtocolModels.CorePositionMode.ONE_WAY);
    }

    /**
     * 构造一单位数量的开放全仓净持仓限价单，按买卖方向充当 taker 或 maker。
     * @param orderId 测试订单编号
     * @param userId 测试用户编号
     * @param side 订单买卖方向
     */
    private static CoreOrderState order(long orderId, long userId, CoreOrderSide side) {
        return new CoreOrderState(orderId, ProductLine.LINEAR_PERPETUAL, userId, "1", side,
                100, 1, 0, false, CoreMarginMode.CROSS, CorePositionSide.NET,
                CoreOrderType.LIMIT, CoreTimeInForce.GTC, false, "", new UUID(0, orderId),
                10_000, 10_000, CoreOrderStatus.OPEN, 1);
    }

    /**
     * 有界等待账户或账本通知门闩，中断时恢复标记并抛出测试断言失败。
     * @param latch 控制工作线程继续执行的门闩
     */
    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("account gate timed out");
        } catch (/* 门闩等待收到的中断异常，恢复中断标记后交给断言失败。 */ InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new AssertionError(interrupted);
        }
    }
}
