package com.surprising.aeron.service.core;

import static org.assertj.core.api.Assertions.*;

import com.surprising.aeron.model.CoreStateModels.CoreRiskState;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.UserAccountSnapshot;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.risk.RiskMarginCalculator;
import com.surprising.aeron.service.snapshot.state.SnapshotLoader;
import com.surprising.aeron.service.snapshot.state.TradingCoreState;
import com.surprising.aeron.service.treasury.CoreTreasuryState;
import com.surprising.product.api.ProductLine;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 验证持仓身份在账户完成后才能退休：风险记录和持仓都已删除才释放，同一轮删除后重新开仓则继续保留，Owner 不跨线程读取账户表。 */
class OwnerPositionRetirementTest {
    /** 先删除风险并收集提交变化，持仓仍在就保留身份；随后删除实际持仓并完成收集，身份才释放。 */
    @Test
    void deletingRiskOnlyKeepsPositionIdentityThenActualPositionDeletionReleasesIt()
            throws Exception {
        try (
                /* 本场景自动关闭的持仓退休夹具 */ var fixture = new Fixture(); /* 禁止 Owner 直接读账户状态的保护器 */
                var guard = new OwnerAccountReadGuard(fixture.accountBook)) {
            fixture.applyLane(() -> {
                com.surprising.aeron.service.core.CoreStateTestFixtures.deleteRiskSnapshot(
                        fixture.accountBook, fixture.key);
                return null;
            });
            fixture.accountBook.clearCommittedChanges(fixture.identities);
            assertThat(fixture.identities.preparedPositionKey(7, "1")).isEqualTo(fixture.key);
            fixture.applyLane(() -> {
                com.surprising.aeron.service.core.CoreStateTestFixtures.deletePosition(
                        fixture.accountBook, fixture.key, 7);
                return null;
            });
            fixture.accountBook.clearCommittedChanges(fixture.identities);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> fixture.identities.preparedPositionKey(7, "1"))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /** 先删除持仓但保留风险记录，身份继续存在；后续提交再删除风险，身份才能退休。 */
    @Test
    void riskDeletionReleasesIdentityWhenPositionWasDeletedInPreviousCommit() throws Exception {
        try (
                /* 本场景自动关闭的持仓退休夹具 */ var fixture = new Fixture(); /* 禁止 Owner 直接读账户状态的保护器 */
                var guard = new OwnerAccountReadGuard(fixture.accountBook)) {
            fixture.applyLane(() -> {
                com.surprising.aeron.service.core.CoreStateTestFixtures.deletePosition(
                        fixture.accountBook, fixture.key, 7);
                return null;
            });
            fixture.accountBook.clearCommittedChanges(fixture.identities);
            assertThat(fixture.identities.preparedPositionKey(7, "1")).isEqualTo(fixture.key);
            fixture.applyLane(() -> {
                com.surprising.aeron.service.core.CoreStateTestFixtures.deleteRiskSnapshot(
                        fixture.accountBook, fixture.key);
                return null;
            });
            fixture.accountBook.clearCommittedChanges(fixture.identities);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> fixture.identities.preparedPositionKey(7, "1"))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /** 同一次 Lane 操作内删除持仓和风险后重新放回持仓，完成证明必须反映重新开仓；最终再删持仓才释放身份。 */
    @Test
    void riskRemovalProofReflectsReopenedPositionAtLaneCompletion() throws Exception {
        try (
                /* 本场景自动关闭的持仓退休夹具 */ var fixture = new Fixture(); /* 禁止 Owner 直接读账户状态的保护器 */
                var guard = new OwnerAccountReadGuard(fixture.accountBook)) {
            fixture.applyLane(() -> {
                com.surprising.aeron.service.core.CoreStateTestFixtures.deletePosition(
                        fixture.accountBook, fixture.key, 7);
                com.surprising.aeron.service.core.CoreStateTestFixtures.deleteRiskSnapshot(
                        fixture.accountBook, fixture.key);
                fixture.accountBook.putPosition(fixture.key, fixture.position);
                return null;
            });
            fixture.accountBook.clearCommittedChanges(fixture.identities);
            assertThat(fixture.identities.preparedPositionKey(7, "1")).isEqualTo(fixture.key);
            fixture.applyLane(() -> {
                com.surprising.aeron.service.core.CoreStateTestFixtures.deletePosition(
                        fixture.accountBook, fixture.key, 7);
                return null;
            });
            fixture.accountBook.clearCommittedChanges(fixture.identities);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> fixture.identities.preparedPositionKey(7, "1"))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /** 本组测试共用的真实账户与持仓夹具，持有一个用户的持仓身份及其运行时。 */
    private static final class Fixture implements AutoCloseable {
        /** Owner 持有的业务身份注册表。 */
        final IdIndex identities = new IdIndex();

        /** 执行实际 Lane 操作的账户运行时。 */
        final AccountBook accountBook;

        /** 本夹具持仓的规范身份键。 */
        final long key;

        /** 夹具初始及重新开仓时使用的持仓值。 */
        final Position position;

        /** 建立线性永续币对、账户 Lane、一个持仓身份及配对风险记录，清理初始化变化后启动账户工作线程。 */
        Fixture() {
            // 夹具固定使用的线性永续产品线
            var line = ProductLine.LINEAR_PERPETUAL;
            // 用于建立持仓身份的测试合约
            var instrument =
                    CoreInstrument.from(
                            line,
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
            // 包含测试合约的初始业务状态
            var initial =
                    new TradingCoreState(
                            line,
                            0,
                            Map.of(
                                    7L,
                                    new UserAccountSnapshot(
                                            line,
                                            7,
                                            0,
                                            java.util.Map.of(),
                                            java.util.Map.of(),
                                            java.util.Map.of(),
                                            com.surprising.aeron.protocol.CoreProtocolModels
                                                    .CorePositionMode.ONE_WAY)),
                            Map.of(),
                            Map.of("1", instrument),
                            CoreRiskState.empty(),
                            CoreTreasuryState.empty(),
                            java.util.Map.of(),
                            java.util.Map.of(),
                            java.util.Map.of(),
                            java.util.Map.of());
            accountBook = SnapshotLoader.loadSnapshot(initial, identities);
            // 合约注册后的稠密符号编号
            // 结算资产对应的稠密资产编号
            int symbol = identities.symbolId("1"), asset = identities.assetId("USDT");
            key = identities.positionKey(7, instrument, CorePositionSide.NET);
            position =
                    new Position(
                            7,
                            symbol,
                            asset,
                            CoreMarginMode.CROSS,
                            CorePositionSide.NET,
                            instrument,
                            2,
                            100,
                            200,
                            0,
                            0);
            accountBook.putPosition(key, position);
            accountBook.putRiskSnapshot(
                    key,
                    new RiskMarginCalculator.Snapshot(
                            7, symbol, CorePositionSide.NET, 9, 1_000, 20, 100, 100_000));
            accountBook.clearChangedKeys();
        }

        /**
         * 把指定状态变化交给用户所属控制 Lane，并等待真实控制回执；本方法不替测试自动收集提交变化。
         *
         * @param mutation 必须在所属 Lane 执行的测试状态变化
         */
        void applyLane(java.util.function.Supplier<Object> mutation) {
            accountBook.dispatchControlLanes(
                    accountBook.topology().accountLaneMask(7), /* 控制任务传入的 Lane 编号，夹具闭包已经固定目标用户 */
                    ignored -> mutation.get());
            // 等待控制 Lane 完成的五秒单调截止时间
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (!accountBook.pollControlLanes()) {
                if (System.nanoTime() >= deadline)
                    throw new AssertionError("Lane deletion timeout");
                Thread.onSpinWait();
            }
        }

        /** 关闭夹具实际账户运行时和所属资源。 */
        @Override
        public void close() {
            accountBook.close();
        }
    }
}
