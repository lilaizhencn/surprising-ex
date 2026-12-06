package com.surprising.trading.order.exception;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.protocol.CoreResultCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OrderCommandRejectedExceptionTest {

    @Test
    @DisplayName("账户不存在或币种余额不存在的文案不得写成可用余额不足")
    void shouldNotDescribeMissingAccountOrBalanceAsInsufficientFunds() {
        assertThat(new OrderCommandRejectedException(CoreResultCode.USER_NOT_FOUND).getMessage())
                .isEqualTo("The trading account does not exist.")
                .doesNotContain("Insufficient available balance");
        assertThat(new OrderCommandRejectedException(CoreResultCode.BALANCE_NOT_FOUND).getMessage())
                .isEqualTo("The requested asset balance does not exist.")
                .doesNotContain("Insufficient available balance");
        assertThat(
                        new OrderCommandRejectedException(
                                        CoreResultCode.INSUFFICIENT_AVAILABLE_BALANCE)
                                .getMessage())
                .isEqualTo("Insufficient available balance.");
    }
}
