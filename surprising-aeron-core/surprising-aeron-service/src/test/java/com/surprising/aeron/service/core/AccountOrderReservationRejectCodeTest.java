package com.surprising.aeron.service.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.PlaceOrderCommand;
import com.surprising.aeron.service.order.state.RuntimeTestStateTransitions;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.product.api.ProductLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 核对下单预留把账户不存在、币种余额不存在和可用不足拆成三个业务码； 真正可用不足时仍按 availableUnits 与所需预留比较，且不改写原账户状态。 */
class AccountOrderReservationRejectCodeTest {

    private final RuntimeTestStateTransitions reducer = new RuntimeTestStateTransitions();

    @Test
    @DisplayName("用户不存在时拒绝 USER_NOT_FOUND，而不是可用余额不足")
    void shouldRejectMissingUserAsUserNotFound() {
        TradingCoreState state = CoreStateTestFixtures.withInstrument(reducer, ProductLine.SPOT);
        assertThat(state.users().get(101L)).isNull();
        assertRejected(state, 101, "USER_NOT_FOUND");
        assertThat(state.users().get(101L)).isNull();
        assertThat(state.orders()).isEmpty();
    }

    @Test
    @DisplayName("账户存在但没有所需币种余额时拒绝 BALANCE_NOT_FOUND，而不是可用余额不足")
    void shouldRejectMissingAssetBalanceAsBalanceNotFound() {
        TradingCoreState state = CoreStateTestFixtures.withInstrument(reducer, ProductLine.SPOT);
        state = reducer.adjustBalance(state, 101, new BalanceAdjustmentCommand("BTC", 20));
        assertThat(state.users().get(101L)).isNotNull();
        assertThat(state.users().get(101L).balances().get("USDT")).isNull();
        long hash = state.businessStateHash();
        assertRejected(state, 101, "BALANCE_NOT_FOUND");
        assertThat(state.businessStateHash()).isEqualTo(hash);
        assertThat(state.orders()).isEmpty();
        assertThat(CoreStateTestFixtures.totalUnits(state.users().get(101L), "BTC")).isEqualTo(20);
    }

    @Test
    @DisplayName("账户和币种余额都在、可用小于预留时仍拒绝 INSUFFICIENT_AVAILABLE_BALANCE，且不改写原状态")
    void shouldKeepInsufficientAvailableBalanceWhenFundsAreShort() {
        TradingCoreState state = fundedUsdt(99);
        assertThat(state.users().get(101L)).isNotNull();
        assertThat(state.users().get(101L).balances().get("USDT").availableUnits()).isEqualTo(99);
        long hash = state.businessStateHash();
        assertRejected(state, 101, "INSUFFICIENT_AVAILABLE_BALANCE");
        assertThat(state.businessStateHash()).isEqualTo(hash);
        assertThat(state.orders()).isEmpty();
        assertThat(state.users().get(101L).balances().get("USDT").availableUnits()).isEqualTo(99);
        assertThat(state.users().get(101L).balances().get("USDT").lockedUnits()).isZero();
    }

    @Test
    @DisplayName("可用余额刚好够预留时应当下单成功，证明不足判定没有被放宽或收紧")
    void shouldAcceptOrderWhenAvailableEqualsRequiredReservation() {
        TradingCoreState placed = reducer.placeOrder(fundedUsdt(100), 101, buyOrder(1));
        assertThat(placed.orders().get(1L)).isNotNull();
        assertThat(placed.users().get(101L).balances().get("USDT").availableUnits()).isZero();
        assertThat(placed.users().get(101L).balances().get("USDT").lockedUnits()).isEqualTo(100);
    }

    private void assertRejected(TradingCoreState state, long userId, String code) {
        assertThatThrownBy(() -> reducer.placeOrder(state, userId, buyOrder(1)))
                .isInstanceOfSatisfying(
                        CoreStateRejectedException.class,
                        exception -> {
                            assertThat(exception.code()).isEqualTo(code);
                            if (!"INSUFFICIENT_AVAILABLE_BALANCE".equals(code)) {
                                assertThat(exception.getMessage())
                                        .doesNotContain("available balance is insufficient");
                            }
                        });
    }

    private TradingCoreState fundedUsdt(long units) {
        return reducer.adjustBalance(
                CoreStateTestFixtures.withInstrument(reducer, ProductLine.SPOT),
                101,
                new BalanceAdjustmentCommand("USDT", units));
    }

    private static PlaceOrderCommand buyOrder(long orderId) {
        return new PlaceOrderCommand(
                orderId,
                "1",
                CoreOrderSide.BUY,
                10,
                10,
                false,
                com.surprising.aeron.protocol.CoreProtocolModels.CoreMarginMode.CROSS,
                com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide.NET,
                com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType.LIMIT,
                com.surprising.aeron.protocol.CoreProtocolModels.CoreTimeInForce.GTC,
                false,
                "");
    }
}
