package com.surprising.aeron.service.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.RegisterInstrumentCommand;
import com.surprising.aeron.service.account.AccountCommandService;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.command.InstrumentConfigurationCommands;
import com.surprising.aeron.service.order.state.RuntimeTestStateTransitions;
import com.surprising.aeron.service.snapshot.state.SnapshotLoader;
import com.surprising.aeron.service.snapshot.state.SnapshotWriter;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.product.api.ProductLine;
import org.junit.jupiter.api.Test;

/** 直接调用运行时转换入口验证划转、余额、风险控制、标的、持仓模式及杠杆，并将物化结果和冷转换辅助比较。辅助本身复用既有业务实现，不是独立金融公式；这些用例主要覆盖未激活的冷路径。 */
class RuntimeStateTransitionsTest {

    /** 恢复五条未完成划转，按每页两条依次读到一二、三四、五，再回绕到一二，确认查询游标不删除待完成事实。 */
    @Test
    void pendingQueriesAdvancePastPermanentlyPendingPrefixAndWrap() {
        // 当前用例变更前的完整状态，作为投影起点及未变断言基线
        var before = TradingCoreState.empty(ProductLine.SPOT);
        // 本次投影独用的整数身份表，与对应运行时成对使用
        var identities = new IdIndex();
        try (
        /* 从变更前状态投影的冷运行时，供直接转换和结果物化使用 */ var accountBook =
                SnapshotLoader.loadSnapshot(before, identities)) {
            // 只为分页用例构造的五条待转记录，恢复后保留全部事实
            var pending =
                    new java.util.TreeMap<
                            Long,
                            com.surprising.aeron.protocol.CoreProtocolModels
                                    .TransferFundsCommand>();
            for (/* 当前生成的待转业务 ID，从一到五 */ long id = 1; id <= 5; id++)
                pending.put(
                        id,
                        new TransferFundsCommand(
                                id,
                                ProductLine.SPOT,
                                ProductLine.LINEAR_PERPETUAL,
                                "SPOT",
                                "USDT_PERPETUAL",
                                "USDT",
                                1,
                                "r" + id,
                                "",
                                7L,
                                7L));
            accountBook.restorePendingTransfers(pending);
            for (long[] expected : new long[][] {{1, 2}, {3, 4}, {5}, {1, 2}}) {
                var page = accountBook.pendingTransferRoutes(2);
                assertThat(page.ids()).containsExactly(expected);
                for (long id : page.ids())
                    assertThat(accountBook.pendingTransfer(id)).isEqualTo(pending.get(id));
                accountBook.completePendingTransferPage(page);
            }
            assertThat(accountBook.pendingTransfersSnapshot()).isEqualTo(pending);
        }
    }

    /** 向跨产品线待转账扣除二百五十，重复转出不再扣款；完成后移除待转记录，重复完成不再改变状态。 */
    @Test
    void productTransferUsesOnlyBoundedRuntimeState() {
        // 当前用例变更前的完整状态，作为投影起点及未变断言基线
        TradingCoreState before =
                new RuntimeTestStateTransitions()
                        .adjustBalance(
                                TradingCoreState.empty(ProductLine.SPOT),
                                7,
                                new BalanceAdjustmentCommand("USDT", 1_000));
        // 本次投影独用的整数身份表，与对应运行时成对使用
        IdIndex identities = new IdIndex();
        // 从变更前状态投影的冷运行时，供直接转换和结果物化使用
        AccountBook accountBook = SnapshotLoader.loadSnapshot(before, identities);
        // 同一用户七从现货向正向永续划转二百五十的请求，目标或源用例分别执行相应一步
        TransferFundsCommand transfer =
                new TransferFundsCommand(
                        91L,
                        ProductLine.SPOT,
                        ProductLine.LINEAR_PERPETUAL,
                        "FUNDING",
                        "USDT_PERPETUAL",
                        "USDT",
                        250L,
                        "transfer-91",
                        "product allocation",
                        7L,
                        7L);

        var task = new AccountCommandService();
        LedgerControlTestSupport.await(
                accountBook, task.prepareTransferOut(accountBook, identities, 7L, transfer));
        assertThat(task.stateChanged()).isTrue();
        assertThat(accountBook.pendingTransfer(91L)).isNotNull();
        assertThat(accountBook.balance(7L, identities.assetId("USDT")).availableUnits())
                .isEqualTo(750L);
        long beforeRetry = accountBook.revision();
        LedgerControlTestSupport.await(
                accountBook, task.prepareTransferOut(accountBook, identities, 7L, transfer));
        assertThat(accountBook.revision()).isEqualTo(beforeRetry);
        assertThat(accountBook.balance(7L, identities.assetId("USDT")).availableUnits())
                .isEqualTo(750L);

        assertThat(AccountCommandService.completeTransfer(accountBook, 7L, 91L)).isTrue();
        assertThat(accountBook.pendingTransfer(91L)).isNull();
        assertThat(AccountCommandService.completeTransfer(accountBook, 7L, 91L)).isFalse();
    }

    /** 在目标永续运行时直接执行一次转入，断言收款用户增加二百五十；此用例没有另行验证重复转入去重。 */
    @Test
    void transferInCreditsTargetRuntime() {
        var transfer =
                new TransferFundsCommand(
                        91L,
                        ProductLine.SPOT,
                        ProductLine.LINEAR_PERPETUAL,
                        "SPOT",
                        "USDT_PERPETUAL",
                        "USDT",
                        250,
                        "transfer-91",
                        "product allocation",
                        7,
                        7);
        try (var core = new TradingCore(ProductLine.LINEAR_PERPETUAL)) {
            var message =
                    new com.surprising.aeron.protocol.CoreMessage(
                            com.surprising.aeron.protocol.CoreMessageHeader.command(
                                    com.surprising.aeron.protocol.CoreMessageType.TRANSFER_IN,
                                    new java.util.UUID(91, 1),
                                    ProductLine.LINEAR_PERPETUAL,
                                    com.surprising.aeron.protocol.CoreProtocolModels.CommandSource
                                            .OPERATIONS,
                                    1,
                                    1,
                                    7,
                                    1,
                                    1),
                            com.surprising.aeron.protocol.TradingCommandCodec.encodeTransferFunds(
                                    transfer));
            assertThat(
                            com.surprising.aeron.service.order.CoreTestCompletion
                                    .applyAsynchronously(core, message)
                                    .status())
                    .isEqualTo(
                            com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus
                                    .APPLIED);
            assertThat(
                            com.surprising.aeron.service.order.CoreTestCompletion.userState(core, 7)
                                    .balances())
                    .singleElement()
                    .satisfies(balance -> assertThat(balance.availableUnits()).isEqualTo(250L));
        }
    }

    /** 六产品线逐一直接调整用户余额，物化结果应和冷转换辅助得到的完整状态相同。 */
    @Test
    void adjustsBalanceDirectlyInRuntimeAcrossEveryProductLine() {
        // 复用原业务转换的冷状态辅助，用来比较入口与物化一致性
        RuntimeTestStateTransitions reference = new RuntimeTestStateTransitions();
        for (ProductLine /* 当前正在验证余额转换的独立产品线 */ productLine : ProductLine.values()) {
            // 当前用例变更前的完整状态，作为投影起点及未变断言基线
            TradingCoreState before = TradingCoreState.empty(productLine);
            // 给用户七注入 USDT 一千的余额调整命令
            BalanceAdjustmentCommand command = new BalanceAdjustmentCommand("USDT", 1_000);
            // 冷转换辅助对同一输入生成的预期完整状态
            TradingCoreState expected = reference.adjustBalance(before, 7, command);
            // 本次投影独用的整数身份表，与对应运行时成对使用
            IdIndex identities = new IdIndex();
            // 从变更前状态投影的冷运行时，供直接转换和结果物化使用
            AccountBook accountBook = SnapshotLoader.loadSnapshot(before, identities);

            LedgerControlTestSupport.await(
                    accountBook,
                    new AccountCommandService()
                            .prepareBalanceAdjustment(
                                    accountBook,
                                    identities,
                                    7,
                                    command.asset(),
                                    command.deltaUnits()));

            assertThat(SnapshotWriter.writeSnapshot(accountBook, identities))
                    .as(productLine.name())
                    .isEqualTo(expected);
        }
    }

    /** 余额十时尝试扣十一，确认抛异常且完整物化状态保持原值。 */
    @Test
    void rejectedBalanceAdjustmentLeavesRuntimeUnchanged() {
        // 当前用例变更前的完整状态，作为投影起点及未变断言基线
        TradingCoreState before =
                new RuntimeTestStateTransitions()
                        .adjustBalance(
                                TradingCoreState.empty(ProductLine.SPOT),
                                7,
                                new BalanceAdjustmentCommand("USDT", 10));
        // 本次投影独用的整数身份表，与对应运行时成对使用
        IdIndex identities = new IdIndex();
        // 从变更前状态投影的冷运行时，供直接转换和结果物化使用
        AccountBook accountBook = SnapshotLoader.loadSnapshot(before, identities);

        assertThatThrownBy(() ->
                        LedgerControlTestSupport.await(
                                accountBook,
                                new AccountCommandService()
                                        .prepareBalanceAdjustment(
                                                accountBook, identities, 7, "USDT", -11)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(SnapshotWriter.writeSnapshot(accountBook, identities)).isEqualTo(before);
    }

    /** 按原版本和固定业务时间修改风险扫描控制，物化后与冷转换结果相同。 */
    @Test
    void updatesRiskScanControlDirectlyInRuntime() {
        // 当前用例变更前的完整状态，作为投影起点及未变断言基线
        TradingCoreState before = TradingCoreState.empty(ProductLine.LINEAR_PERPETUAL);
        // 按当前控制版本启用扫描并指定扫描间隔与批量上限的风险控制命令
        UpdateRiskScanControlCommand command =
                new UpdateRiskScanControlCommand(
                        before.riskState().scanControl().version(),
                        "runtime-owner",
                        true,
                        25,
                        64,
                        "qa",
                        "runtime authority");
        // 冷转换辅助对同一输入生成的预期完整状态
        TradingCoreState expected =
                new RuntimeTestStateTransitions().updateRiskScanControl(before, command, 123);
        // 本次投影独用的整数身份表，与对应运行时成对使用
        IdIndex identities = new IdIndex();
        // 从变更前状态投影的冷运行时，供直接转换和结果物化使用
        AccountBook accountBook = SnapshotLoader.loadSnapshot(before, identities);

        accountBook.updateRiskScanControl(command, 123);

        assertThat(SnapshotWriter.writeSnapshot(accountBook, identities)).isEqualTo(expected);
    }

    /** 直接在空现货运行时注册标的一，并与冷转换的注册结果比较；本用例未执行已有配置更新分支。 */
    @Test
    void upsertsInstrumentDirectlyInRuntime() {
        // 当前用例变更前的完整状态，作为投影起点及未变断言基线
        TradingCoreState before = TradingCoreState.empty(ProductLine.SPOT);
        // 标的一的现货注册命令，使用 BTC 基础资产和 USDT 报价及结算
        RegisterInstrumentCommand command =
                new RegisterInstrumentCommand(
                        "1", "BTC", "USDT", "USDT", 1, 1, 1, null, 0, 0, 0, -1, 0);
        // 冷转换辅助对同一输入生成的预期完整状态
        TradingCoreState expected =
                new RuntimeTestStateTransitions().registerInstrument(before, command);
        // 本次投影独用的整数身份表，与对应运行时成对使用
        IdIndex identities = new IdIndex();
        // 从变更前状态投影的冷运行时，供直接转换和结果物化使用
        AccountBook accountBook = SnapshotLoader.loadSnapshot(before, identities);

        InstrumentConfigurationCommands.applyConfiguration(accountBook, identities, command);

        assertThat(SnapshotWriter.writeSnapshot(accountBook, identities)).isEqualTo(expected);
    }

    /** 将用户切到双向持仓，验证首次有变化、物化状态一致，相同模式再次提交无变化。 */
    @Test
    void updatesPositionModeDirectlyInRuntime() {
        // 当前用例变更前的完整状态，作为投影起点及未变断言基线
        TradingCoreState before = TradingCoreState.empty(ProductLine.LINEAR_PERPETUAL);
        // 把用户七切换为双向持仓模式的命令
        UpdatePositionModeCommand command = new UpdatePositionModeCommand(CorePositionMode.HEDGE);
        // 冷转换辅助对同一输入生成的预期完整状态
        TradingCoreState expected =
                new RuntimeTestStateTransitions().updatePositionMode(before, 7, command);
        // 本次投影独用的整数身份表，与对应运行时成对使用
        IdIndex identities = new IdIndex();
        // 从变更前状态投影的冷运行时，供直接转换和结果物化使用
        AccountBook accountBook = SnapshotLoader.loadSnapshot(before, identities);

        var task = new AccountCommandService();
        LedgerControlTestSupport.await(
                accountBook, task.preparePositionModeChange(accountBook, 7, command));
        assertThat(task.stateChanged()).isTrue();

        assertThat(SnapshotWriter.writeSnapshot(accountBook, identities)).isEqualTo(expected);
        LedgerControlTestSupport.await(
                accountBook, task.preparePositionModeChange(accountBook, 7, command));
        assertThat(task.stateChanged()).isFalse();
    }

    /** 注册正向永续标的后把全仓杠杆改为五倍，验证直接转换有变化且完整物化状态一致。 */
    @Test
    void updatesLeverageDirectlyInRuntime() {
        // 复用原业务转换的冷状态辅助，用来比较入口与物化一致性
        RuntimeTestStateTransitions reference = new RuntimeTestStateTransitions();
        // 当前用例变更前的完整状态，作为投影起点及未变断言基线
        TradingCoreState before =
                reference.registerInstrument(
                        TradingCoreState.empty(ProductLine.LINEAR_PERPETUAL),
                        new RegisterInstrumentCommand(
                                "1",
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
                                                        50_000))),
                                0,
                                0,
                                0,
                                -1,
                                0));
        // 把用户七标的一的全仓杠杆改为五倍的命令
        UpdateLeverageCommand command =
                new UpdateLeverageCommand("1", CoreMarginMode.CROSS, 5_000_000);
        // 冷转换辅助对同一输入生成的预期完整状态
        TradingCoreState expected = reference.updateLeverage(before, 7, command);
        // 本次投影独用的整数身份表，与对应运行时成对使用
        IdIndex identities = new IdIndex();
        // 从变更前状态投影的冷运行时，供直接转换和结果物化使用
        AccountBook accountBook = SnapshotLoader.loadSnapshot(before, identities);

        var task = new AccountCommandService();
        LedgerControlTestSupport.await(
                accountBook, task.prepareLeverageChange(accountBook, identities, 7, command));
        assertThat(task.stateChanged()).isTrue();

        assertThat(SnapshotWriter.writeSnapshot(accountBook, identities)).isEqualTo(expected);
    }
}
