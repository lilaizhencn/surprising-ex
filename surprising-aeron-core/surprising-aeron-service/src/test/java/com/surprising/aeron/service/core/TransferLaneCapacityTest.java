package com.surprising.aeron.service.core;

import static org.assertj.core.api.Assertions.*;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.AccountCommandService;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.snapshot.state.SnapshotLoader;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.product.api.ProductLine;
import org.junit.jupiter.api.Test;

/** 待转容量边界测试，先冷填路由和账户记录，再启动账户线程；预填记录没有实际扣款，不把它当作快照恢复或完整历史资金流水。 */
class TransferLaneCapacityTest {
    /** 预填到上限后拒绝新身份但允许同身份重试；完成一项释放容量后新划转才扣1，最终余额99且容量重新用满。 */
    @Test
    void fullRoutingCapacityRejectsBeforeDebitButAllowsIdenticalRetryAndCompletion() {
        // 本例冷投影与账户任务共用的身份表
        var identities = new IdIndex();
        try (
        /* 先冷准备再启动账户线程的原运行时 */ var accountBook =
                SnapshotLoader.loadSnapshot(TradingCoreState.empty(ProductLine.SPOT), identities)) {
            LedgerControlTestSupport.await(
                    accountBook,
                    new AccountCommandService()
                            .prepareBalanceAdjustment(accountBook, identities, 7, "USDT", 100));
            // 预填第一项与后续相同重试共用的划转参数
            var first = command(1);
            // 直接冷填有限容量状态，再启动账户线程；本例没有快照恢复。
            for (
                    /* 预填待完成记录的正值身份循环下标 */ int id = 1;
                    id <= com.surprising.aeron.service.treasury.SystemFunds.MAX_PENDING_TRANSFERS;
                    id++) accountBook.putPendingTransfer(id == 1 ? first : command(id));
            accountBook.clearChangedKeys();

            assertThat(accountBook.hasPendingTransferCapacity()).isFalse();
            // 超过初始容量的下一个新划转身份
            var next =
                    command(
                            com.surprising.aeron.service.treasury.SystemFunds.MAX_PENDING_TRANSFERS
                                    + 1L);
            // 复用的账户转出控制任务
            var task = new AccountCommandService();
            assertThatThrownBy(() -> task.prepareTransferOut(accountBook, identities, 7, next))
                    .hasMessageContaining("capacity is full");
            task.prepareTransferOut(accountBook, identities, 7, first);
            LedgerControlTestSupport.await(accountBook, task::getAsBoolean);
            assertThat(accountBook.pendingTransferUser(1)).isEqualTo(7);
            // 释放第一条待转记录的完成续步
            var completion =
                    new AccountCommandService().prepareTransferCompletion(accountBook, 7, 1);
            LedgerControlTestSupport.await(accountBook, completion);
            assertThat(accountBook.hasPendingTransferCapacity()).isTrue();
            task.prepareTransferOut(accountBook, identities, 7, next);
            LedgerControlTestSupport.await(accountBook, task::getAsBoolean);
            assertThat(accountBook.hasPendingTransferCapacity()).isFalse();
            assertThat(accountBook.pendingTransferUser(next.transferId())).isEqualTo(7);
            // USDT在本例身份表中的内部资产号
            int asset = identities.assetId("USDT");
            assertThat(
                            AccountLaneQueryTestSupport.read(
                                    accountBook,
                                    7,
                                    () -> accountBook.balance(7, asset).availableUnits()))
                    .isEqualTo(99);
        }
    }

    /**
     * 生成用户7向另一产品用户8转出1 USDT的固定参数，只有业务ID变化。
     *
     * @param id 本次待转记录的业务ID
     */
    private static TransferFundsCommand command(long id) {
        return new TransferFundsCommand(
                id,
                ProductLine.SPOT,
                ProductLine.LINEAR_PERPETUAL,
                "SPOT",
                "USDT_PERPETUAL",
                "USDT",
                1,
                "capacity",
                "",
                7,
                8);
    }
}
