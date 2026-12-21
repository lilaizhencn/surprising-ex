package com.surprising.aeron.service.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 账户作用域只允许 Owner 进入，失败和退出后不得残留。 */
class RuntimeExecutionScopeTest {
    @Test
    void nestedScopeCannotOverwriteTheOwnerScope() {
        try (var book = new AccountBook()) {
            book.dispatchControlLanes(
                    1,
                    id -> {
                        var lane = book.currentLaneCommandScope();
                        assertThat(lane).isSameAs(book.accountLane(0));
                        assertThatThrownBy(() -> book.inLaneCommandScope(lane, ignored -> null))
                                .isInstanceOf(IllegalStateException.class);
                        assertThat(book.currentLaneCommandScope()).isSameAs(lane);
                        return id;
                    });
            assertThat(book.pollControlLanes()).isTrue();
            assertThat(book.controlLaneResult(0)).isEqualTo(0);
            assertThat(book.currentLaneCommandScope()).isNull();
        }
    }

    /** Owner 在冷作用域内新建普通线程，检查它看不到账户或成交作用域，也不能取得 Owner 权限或进入另一 Lane；线程结束后原 Owner 作用域仍完整并最终清空。 */
    @Test
    void unrelatedReaderCannotInheritAnActiveOwnerLaneScope() throws Exception {
        try (
        /* 当前生产拓扑的测试运行时，用例退出时自动关闭 */ var accountBook =
                new AccountBook(
                        com.surprising.aeron.service.core.CoreStateTestFixtures.DEFAULT_TOPOLOGY)) {
            // 把普通读取线程的断言异常带回 Owner 测试线程的原子槽
            var failure = new AtomicReference<Throwable>();
            accountBook.inLaneCommandScope(
                    accountBook.accountLanes[0], /* Owner 当前临时作用域所属 Lane，用于核对退出前没有被其他线程覆盖 */
                    lane -> {
                        // 在 Owner 作用域仍活跃时创建的普通平台线程，不应继承任何业务权限
                        Thread reader =
                                Thread.ofPlatform()
                                        .start(() -> {
                                            try {
                                                assertThat(accountBook.currentLaneCommandScope())
                                                        .isNull();
                                                assertThat(
                                                                accountBook
                                                                        .currentMatcherSettlementChangesScope())
                                                        .isNull();
                                                assertThatThrownBy(accountBook::assertOwner)
                                                        .isInstanceOf(IllegalStateException.class);
                                                assertThatThrownBy(() ->
                                                                accountBook.inLaneCommandScope(
                                                                        lane, /* 当前控制 Lane 或试图进入的另一 Lane，本回调不读取业务正文 */
                                                                        ignored -> null))
                                                        .isInstanceOf(IllegalStateException.class);
                                            } catch (
                                                    /* 普通读取线程捕获的断言或门禁异常，保存后让测试线程核对 */ Throwable
                                                            thrown) {
                                                failure.set(thrown);
                                            }
                                        });
                        try {
                            reader.join(TimeUnit.SECONDS.toMillis(5));
                        } catch (/* 等待门闩或普通线程退出时的中断，转为测试失败 */ InterruptedException interrupted) {
                            throw new AssertionError(interrupted);
                        }
                        assertThat(reader.isAlive()).isFalse();
                        assertThat(accountBook.currentLaneCommandScope()).isSameAs(lane);
                        return null;
                    });
            assertThat(failure.get()).isNull();
            assertThat(accountBook.currentLaneCommandScope()).isNull();
        }
    }
}
