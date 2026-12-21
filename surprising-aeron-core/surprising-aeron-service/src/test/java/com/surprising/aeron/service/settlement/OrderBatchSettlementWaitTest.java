package com.surprising.aeron.service.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.service.core.AccountBook;
import org.junit.jupiter.api.Test;

/** 完成回执等待与复用边界测试。用直接构造和反射隔离完成位及 Owner 缓存契约，不在这些用例中执行真实成交资金计算。 */
class OrderBatchSettlementWaitTest {
    /** 在批量账户作用域中尝试收集及回收未完成事件，检查两者均拒绝且事件仍未完成。 */
    @Test
    void incompleteItemCannotBeCollectedOrRecycled() throws Exception {
        try (/* 用例独占并自动关闭的运行时，用于批量作用域或等待入口。 */ var accountBook = new AccountBook()) {
            accountBook.beginOrderBatchMutationScope();
            // 尚未完成的结算或 Lane 变更事件，具体用例观察其完成契约。
            var event = incompleteEvent();
            assertThatThrownBy(() -> accountBook.collectOrderBatchMatcherSettlement(event, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("not ready");
            assertThat(event.complete()).isFalse();
            assertThatThrownBy(() -> accountBook.releaseMatcherSettlement(event))
                    .hasMessageContaining("cannot recycle an incomplete");
            accountBook.endOrderBatchMutationScope();
        }
    }

    /** 发布完成后再次复用时，缓存和完成位必须同时清零。 */
    @Test
    void completionDoesNotLeakAcrossReuse() throws Exception {
        var event = incompleteEvent();
        var publish =
                TradeSettlement.class.getDeclaredMethod(
                        "publishCompletion",
                        com.surprising.aeron.service.account.AccountPartition.class);
        publish.setAccessible(true);
        var reset = TradeSettlement.class.getDeclaredMethod("resetCompletions");
        reset.setAccessible(true);
        try (var book = new AccountBook()) {
            for (int i = 0; i < 2; i++) {
                assertThat(event.complete()).isFalse();
                publish.invoke(event, book.accountLane(0));
                assertThat(event.completedLaneMask()).isOne();
                assertThat(event.complete()).isTrue();
                assertThatThrownBy(() -> publish.invoke(event, book.accountLane(0)))
                        .hasCauseInstanceOf(IllegalStateException.class);
                reset.invoke(event);
                assertThat(event.completedLaneMask()).isZero();
                assertThat(event.complete()).isFalse();
            }
        }
    }

    private static TradeSettlement incompleteEvent() throws Exception {
        var event = new TradeSettlement();
        var mask = TradeSettlement.class.getDeclaredField("requiredLaneMask");
        mask.setAccessible(true);
        mask.setLong(event, 1);
        var published = TradeSettlement.class.getDeclaredField("directPublished");
        published.setAccessible(true);
        published.setBoolean(event, true);
        return event;
    }
}
