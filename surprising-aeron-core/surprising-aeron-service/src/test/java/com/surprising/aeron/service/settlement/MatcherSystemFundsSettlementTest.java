package com.surprising.aeron.service.settlement;

import static org.assertj.core.api.Assertions.*;

import com.surprising.aeron.model.*;
import com.surprising.aeron.model.CoreOrderState;
import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.UserAccountSnapshot;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.treasury.SystemFunds;
import com.surprising.aeron.service.treasury.SystemFundsChange;
import com.surprising.product.api.ProductLine;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 验证结算差额按需创建，复用时不带入前次费用。 */
class MatcherSystemFundsSettlementTest {
    @Test
    void settlementReusesAndClearsFeesBetweenTrades() throws Exception {
        var event = new TradeSettlement();
        var prepare =
                TradeSettlement.class.getDeclaredMethod("prepareSystemFundsChanges", boolean.class);
        prepare.setAccessible(true);
        var storage = TradeSettlement.class.getDeclaredField("fundsDelta");
        storage.setAccessible(true);
        prepare.invoke(event, false);
        assertThat(storage.get(event)).isNull();
        prepare.invoke(event, true);
        var delta = (SystemFundsChange) storage.get(event);
        for (int i = 0; i < 64; i++) {
            delta.addFee(2, 5);
            delta.addFee(2, 7);
            assertThat(appliedFee(delta)).isEqualTo(12);
            prepare.invoke(event, i % 2 == 0);
            assertThat(storage.get(event)).isSameAs(delta);
            assertThat(appliedFee(delta)).isZero();
        }
    }

    private static long appliedFee(SystemFundsChange delta) {
        SystemFunds systemFunds = new SystemFunds();
        delta.apply(systemFunds);
        return systemFunds.fee(2);
    }

    /**
     * 为测试订单构造含 USDT 余额及衍生品保证金预留的冷用户状态。
     *
     * @param userId 测试用户编号
     * @param order 需要在冷用户状态中建立保证金预留的订单
     */
    private static UserAccountSnapshot user(long userId, CoreOrderState order) {
        return new UserAccountSnapshot(
                ProductLine.LINEAR_PERPETUAL,
                userId,
                1,
                Map.of("USDT", new AssetBalance("USDT", 800, 100)),
                Map.of(
                        order.orderId(),
                        new OrderFundsReservation.Snapshot(
                                order.orderId(),
                                "1",
                                ReservationKind.DERIVATIVE_MARGIN,
                                "USDT",
                                100,
                                0,
                                0,
                                1)),
                Map.of(),
                com.surprising.aeron.protocol.CoreProtocolModels.CorePositionMode.ONE_WAY);
    }

    /**
     * 构造一单位数量的开放全仓净持仓限价单，按买卖方向充当 taker 或 maker。
     *
     * @param orderId 测试订单编号
     * @param userId 测试用户编号
     * @param side 订单买卖方向
     */
    private static CoreOrderState order(long orderId, long userId, CoreOrderSide side) {
        return new CoreOrderState(
                orderId,
                ProductLine.LINEAR_PERPETUAL,
                userId,
                "1",
                side,
                100,
                1,
                0,
                false,
                CoreMarginMode.CROSS,
                CorePositionSide.NET,
                CoreOrderType.LIMIT,
                CoreTimeInForce.GTC,
                false,
                "",
                new UUID(0, orderId),
                10_000,
                10_000,
                CoreOrderStatus.OPEN,
                1);
    }

    /**
     * 有界等待账户或账本通知门闩，中断时恢复标记并抛出测试断言失败。
     *
     * @param latch 控制工作线程继续执行的门闩
     */
    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS))
                throw new AssertionError("account gate timed out");
        } catch (/* 门闩等待收到的中断异常，恢复中断标记后交给断言失败。 */ InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
