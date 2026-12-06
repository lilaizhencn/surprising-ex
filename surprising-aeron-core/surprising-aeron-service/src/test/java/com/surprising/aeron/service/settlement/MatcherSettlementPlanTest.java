package com.surprising.aeron.service.settlement;

import static org.assertj.core.api.Assertions.*;

import com.surprising.aeron.config.LaneTopology;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.DirectMatcherTestInputs;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.matcher.MatcherEventFixtures;
import com.surprising.aeron.service.matcher.OrderBookEngine;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.order.Order;
import com.surprising.instrument.api.model.InstrumentApiModels.ContractType;
import com.surprising.product.api.ProductLine;
import exchange.core2.core.common.MatcherResult;
import exchange.core2.core.common.OrderAction;
import exchange.core2.core.common.OrderType;
import exchange.core2.core.common.cmd.CommandResultCode;
import exchange.core2.core.common.cmd.OrderCommandType;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 撮合结算计划和事件租约的回归用例。覆盖发布预约、就绪与回收、Lane 票据、原生撮合数量、计划数组及有效前缀复用；有的用例使用实际线程，有的直接构造结果，不代表完整 Cluster 或性能采样。
 */
class MatcherSettlementPlanTest {
    /** 检查未预约 Matcher 发布的事件不能开始或保存结果，重复预约也拒绝；合法预约及发布结束后可收集并回收。 */
    @Test
    void directFactsCannotStartOrPublishWithoutAReservedMatcherSlot() {
        try (/* 本用例独占并在退出时关闭的交易运行时，保存订单、拓扑及结算池。 */ var accountBook = new AccountBook()) {
            // 当前用例解析币对编号及持仓身份的运行时字典。
            var identities = new IdIndex();
            // 固定测试币对一对应的稠密编号。
            int symbol = identities.symbolId("1");
            accountBook.setMetadata(ProductLine.LINEAR_PERPETUAL, 0);
            // 拒绝撤单前的权威订单引用，用于核对事件不替换或修改订单归属。
            var original = order(11, 21, symbol, CoreOrderSide.BUY, 3);
            accountBook.putOrder(original);
            // 当前需要预约、发布、收集并回收的撮合结算事件。
            var event =
                    accountBook.prepareDirectCancellation(
                            1, 21, 11, new java.util.UUID(1, 2), 0, identities, 10, 20);
            assertThatThrownBy(event::beginMatcherPublication)
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() ->
                            event.publishDirectNativeResult(
                                    nativeResult(
                                            CommandResultCode.MATCHING_UNKNOWN_ORDER_ID,
                                            symbol,
                                            1,
                                            List.of()),
                                    1,
                                    1,
                                    2,
                                    11,
                                    1,
                                    0))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(event.resultPrepared()).isFalse();
            assertThat(event.ready()).isFalse();
            event.reserveMatcherPublication();
            assertThatThrownBy(event::reserveMatcherPublication)
                    .isInstanceOf(IllegalStateException.class);
            event.beginMatcherPublication();
            event.publishDirectNativeResult(
                    nativeResult(CommandResultCode.MATCHING_UNKNOWN_ORDER_ID, symbol, 1, List.of()),
                    1,
                    1,
                    2,
                    11,
                    1,
                    0);
            event.completeMatcherPublication();
            assertThat(collect(accountBook, event)).isTrue();
            accountBook.releaseMatcherSettlement(event);
        }
    }

    /** 测试共用的规范 BTC/USDT U 本位永续币对及单档风险限额。 */
    private static final CoreInstrument INSTRUMENT =
            new CoreInstrument(
                    "1",
                    ContractType.LINEAR_PERPETUAL,
                    "BTC",
                    "USDT",
                    "USDT",
                    1,
                    1,
                    1_000_000,
                    new CoreInstrumentRiskLimits(
                            100_000,
                            10_000_000,
                            Long.MAX_VALUE,
                            0,
                            1,
                            List.of(
                                    new CoreRiskLimitBracket(
                                            Long.MAX_VALUE, 10_000_000, 100_000, 50_000))),
                    -10,
                    25,
                    0,
                    null,
                    0);

    /** 在发布完成前检查事件未就绪、没有完成位且无法收集，完成发布后拒绝撤单可收集且原订单引用未变。 */
    @Test
    void matcherPublicationWaitsForReadinessBeforeApplyingAccounts() {
        try (/* 本用例独占并在退出时关闭的交易运行时，保存订单、拓扑及结算池。 */ var accountBook = new AccountBook()) {
            // 当前用例解析币对编号及持仓身份的运行时字典。
            var identities = new IdIndex();
            // 固定测试币对一对应的稠密编号。
            int symbol = identities.symbolId("1");
            accountBook.setMetadata(ProductLine.LINEAR_PERPETUAL, 0);
            // 拒绝撤单前的权威订单引用，用于核对事件不替换或修改订单归属。
            var original = order(11, 21, symbol, CoreOrderSide.BUY, 3);
            accountBook.putOrder(original);
            // 当前需要预约、发布、收集并回收的撮合结算事件。
            var event =
                    accountBook.prepareDirectCancellation(
                            1,
                            original.userId(),
                            original.orderId(),
                            new java.util.UUID(1, 2),
                            0,
                            identities,
                            10,
                            20);
            event.reserveMatcherPublication();
            event.beginMatcherPublication();
            assertThat(event.ready()).isFalse();
            assertThat(event.completedLaneMask()).isZero();
            assertThat(collect(accountBook, event)).isFalse();
            event.publishDirectNativeResult(
                    nativeResult(CommandResultCode.MATCHING_UNKNOWN_ORDER_ID, symbol, 1, List.of()),
                    1,
                    1,
                    2,
                    11,
                    1,
                    0);
            event.completeMatcherPublication();
            assertThat(event.complete()).isTrue();
            assertThat(collect(accountBook, event)).isTrue();
            assertThat(accountBook.order(11)).isSameAs(original);
            accountBook.releaseMatcherSettlement(event);
        }
    }

    /** 先发布同账户后缀事件并检查尚无完成位，再发布前缀并按前缀、后缀顺序收集，最后核对拒绝撤单不改原订单；这里没有提前调用后缀收集来单独验证拒绝越序收集。 */
    @Test
    void matcherPublishedFactsRetireInAccountOrder() {
        try (/* 本用例独占并在退出时关闭的交易运行时，保存订单、拓扑及结算池。 */ var accountBook = new AccountBook()) {
            // 当前用例解析币对编号及持仓身份的运行时字典。
            var identities = new IdIndex();
            // 固定测试币对一对应的稠密编号。
            int symbol = identities.symbolId("1");
            accountBook.setMetadata(ProductLine.LINEAR_PERPETUAL, 0);
            // 拒绝撤单前的权威订单引用，用于核对事件不替换或修改订单归属。
            var original = order(11, 21, symbol, CoreOrderSide.BUY, 3);
            accountBook.putOrder(original);
            // 同账户先行 Core 序号对应的前缀结算事件。
            var first =
                    accountBook.prepareDirectCancellation(
                            1,
                            original.userId(),
                            original.orderId(),
                            new java.util.UUID(1, 2),
                            0,
                            identities,
                            10,
                            20);
            first.reserveMatcherPublication();
            first.beginMatcherPublication();
            // 同账户后行 Core 序号对应的后缀事件，不能越过未完成前缀。
            var suffix =
                    accountBook.prepareDirectCancellation(
                            2,
                            original.userId(),
                            original.orderId(),
                            new java.util.UUID(3, 4),
                            0,
                            identities,
                            30,
                            40);
            suffix.reserveMatcherPublication();
            suffix.beginMatcherPublication();
            suffix.publishDirectNativeResult(
                    nativeResult(CommandResultCode.MATCHING_UNKNOWN_ORDER_ID, symbol, 2, List.of()),
                    2,
                    3,
                    4,
                    11,
                    2,
                    0);
            suffix.completeMatcherPublication();
            assertThat(suffix.completedLaneMask()).isZero();
            first.publishDirectNativeResult(
                    nativeResult(CommandResultCode.MATCHING_UNKNOWN_ORDER_ID, symbol, 1, List.of()),
                    1,
                    1,
                    2,
                    11,
                    1,
                    0);
            first.completeMatcherPublication();
            assertThat(collect(accountBook, first)).isTrue();
            accountBook.releaseMatcherSettlement(first);
            assertThat(collect(accountBook, suffix)).isTrue();
            accountBook.releaseMatcherSettlement(suffix);
            assertThat(accountBook.order(11)).isSameAs(original);
        }
    }

    /**
     * 有界等待测试门闩，超时失败；被中断时恢复中断标记并把异常交给测试。
     *
     * @param latch 由测试主线程或工作线程释放的发布门闩
     */
    private static void awaitPublicationLatch(java.util.concurrent.CountDownLatch latch) {
        try {
            if (!latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                throw new IllegalStateException("test publication signal timed out");
        } catch (/* 有界等待收到的中断异常，恢复中断标记后转换为测试失败。 */ InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("test publication interrupted", failure);
        }
    }

    /** 不注册币对元数据直接构造拒绝撤单，检查完成后没有变化订单身份，原订单仍是同一引用。 */
    @Test
    void rejectedDirectCancelLeavesOrderUnchangedWithoutInstrumentMetadata() {
        try (/* 本用例独占并在退出时关闭的交易运行时，保存订单、拓扑及结算池。 */ var accountBook = new AccountBook()) {
            // 当前用例解析币对编号及持仓身份的运行时字典。
            var identities = new IdIndex();
            // 当前用例固定测试币对的稠密编号。
            int instrumentId = identities.symbolId("1");
            accountBook.setMetadata(ProductLine.LINEAR_PERPETUAL, 0);
            // 拒绝撤单前的权威订单引用，用于核对事件不替换或修改订单归属。
            var original = order(11, 21, instrumentId, CoreOrderSide.BUY, 3);
            accountBook.putOrder(original);
            // 本事件命令 UUID，供原生结果证据匹配。
            var id = new java.util.UUID(1, 2);
            // 当前需要预约、发布、收集并回收的撮合结算事件。
            var event =
                    accountBook.prepareDirectCancellation(
                            1, original.userId(), original.orderId(), id, 0, identities, 10, 20);
            event.reserveMatcherPublication();
            event.publishDirectNativeResult(
                    nativeResult(
                            CommandResultCode.MATCHING_UNKNOWN_ORDER_ID,
                            instrumentId,
                            1,
                            List.of()),
                    1,
                    1,
                    2,
                    11,
                    1,
                    0);
            event.execute(accountBook.accountLane(accountBook.topology().accountLaneId(21)));
            assertThat(event.complete()).isTrue();
            assertThat(event.plan().orderCount()).isZero();
            collect(accountBook, event);
            assertThat(accountBook.order(11)).isSameAs(original);
            accountBook.releaseMatcherSettlement(event);
        }
    }

    /** 实际 Matcher 连续处理两笔买单，共享卖单只能成交五个单位；这里不执行账户结算。 */
    @Test
    void nativeMatcherLimitsSharedMakerAcrossConsecutiveItemsBeforeLaneApplication() {
        try (var adapter = new OrderBookEngine()) {
            DirectMatcherTestInputs.placeDirect(
                    adapter,
                    20,
                    DirectMatcherTestInputs.order(
                            ProductLine.SPOT,
                            10,
                            "1",
                            CoreOrderSide.SELL,
                            CoreOrderType.LIMIT,
                            CoreTimeInForce.GTC,
                            100,
                            5));
            var first =
                    DirectMatcherTestInputs.placeDirect(
                            adapter,
                            21,
                            DirectMatcherTestInputs.order(
                                    ProductLine.SPOT,
                                    11,
                                    "1",
                                    CoreOrderSide.BUY,
                                    CoreOrderType.LIMIT,
                                    CoreTimeInForce.GTC,
                                    100,
                                    3));
            var second =
                    DirectMatcherTestInputs.placeDirect(
                            adapter,
                            22,
                            DirectMatcherTestInputs.order(
                                    ProductLine.SPOT,
                                    12,
                                    "1",
                                    CoreOrderSide.BUY,
                                    CoreOrderType.LIMIT,
                                    CoreTimeInForce.GTC,
                                    100,
                                    3));
            assertThat(first.plan(0).tradeCount()).isOne();
            assertThat(second.plan(0).tradeCount()).isOne();
            assertThat(first.plan(0).matcherEvent(0).size()).isEqualTo(3);
            assertThat(second.plan(0).matcherEvent(0).size()).isEqualTo(2);
            assertThat(first.plan(0).matcherEvent(0).size() + second.plan(0).matcherEvent(0).size())
                    .isEqualTo(5);
        }
    }

    /** 复用计划后由实际 Lane 校验当前 maker，不能沿用前一代较大的剩余量。 */
    @Test
    void reusedNativePlanValidatesCurrentLaneMakerState() {
        var topology = new LaneTopology(1, 4, LaneTopology.DEFAULT_ACCOUNT_LANE_SEED, 16, 16, 16);
        try (var accountBook = new AccountBook(topology)) {
            var identities = new IdIndex();
            int symbol = identities.symbolId("1");
            accountBook.setMetadata(ProductLine.LINEAR_PERPETUAL, 0);
            accountBook.registerInstrument(instrument());
            accountBook.putOrder(order(10, 20, symbol, CoreOrderSide.SELL, 5));
            long takerUser = 21;
            while (topology.accountLaneId(takerUser) == topology.accountLaneId(20)) takerUser++;
            var taker = order(11, takerUser, symbol, CoreOrderSide.BUY, 3);
            accountBook.putOrder(taker);
            var slot = new TradeSettlementPlan();
            var result =
                    nativeResult(
                            CommandResultCode.SUCCESS,
                            symbol,
                            1,
                            List.of(MatcherEventFixtures.trade(10, 20, 100, 3, false, false)));
            slot.buildDirectNative(1, taker, instrument(), result, accountBook);
            var lane = accountBook.accountLaneForUser(20);
            slot.clearReferences();
            var currentMaker = order(10, 20, symbol, CoreOrderSide.SELL, 1);
            accountBook.putOrder(currentMaker);
            slot.buildDirectNative(2, taker, instrument(), result, accountBook);
            var changes = accountBook.acquireMatcherSettlementChanges(1L << lane.laneId());
            changes.directPositionIdentities = true;
            accountBook.enterMatcherSettlementScope(lane, changes);
            try {
                assertThatThrownBy(() ->
                                slot.validateDirectLane(
                                        lane, accountBook, identities, instrument()))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("exceeds Lane maker");
            } finally {
                accountBook.exitMatcherSettlementScope(lane, changes);
                accountBook.releaseMatcherSettlementChanges(changes);
            }
            assertThat(accountBook.order(10)).isSameAs(currentMaker);
            assertThat(currentMaker.remainingQuantitySteps()).isOne();
            assertThat(taker.remainingQuantitySteps()).isEqualTo(3);
        }
    }

    /** 九笔成交启用 maker Lane 链后复用为一笔，新代不能读取旧链尾。 */
    @Test
    void pooledPlanSwitchesFromDeepMakerLaneIndexBackToOneFillWithoutStaleLinks() {
        var topology = new LaneTopology(1, 4, LaneTopology.DEFAULT_ACCOUNT_LANE_SEED, 16, 16, 16);
        try (var accountBook = new AccountBook(topology)) {
            var identities = new IdIndex();
            int symbol = identities.symbolId("1");
            accountBook.setMetadata(ProductLine.LINEAR_PERPETUAL, 0);
            accountBook.registerInstrument(instrument());
            long takerUser = 21;
            while (topology.accountLaneId(takerUser) == topology.accountLaneId(20)) takerUser++;
            var taker = order(11, takerUser, symbol, CoreOrderSide.BUY, 20);
            var events = new java.util.ArrayList<MatcherResult.MatcherEvent>();
            for (int i = 0; i < 9; i++)
                events.add(MatcherEventFixtures.trade(10, 20, 100, 1, false, false));
            var slot = new TradeSettlementPlan();
            slot.buildDirectNative(
                    1,
                    taker,
                    instrument(),
                    nativeResult(CommandResultCode.SUCCESS, symbol, 1, events),
                    accountBook);
            int makerLane = topology.accountLaneId(20), count = 0;
            for (int event = slot.firstMatcherEvent(makerLane);
                    event >= 0;
                    event = slot.nextMatcherEvent(event, makerLane)) count++;
            assertThat(count).isEqualTo(9);
            slot.clearReferences();
            slot.buildDirectNative(
                    2,
                    taker,
                    instrument(),
                    nativeResult(
                            CommandResultCode.SUCCESS,
                            symbol,
                            2,
                            List.of(MatcherEventFixtures.trade(10, 20, 100, 1, false, false))),
                    accountBook);
            assertThat(slot.firstMatcherEvent(makerLane)).isZero();
            assertThat(slot.nextMatcherEvent(0, makerLane)).isEqualTo(-1);
            assertThat(slot.tradeCount()).isOne();
        }
    }

    /** 缩小批次有效前缀后，尾部异代计划不能参与本代读取。 */
    @Test
    void smallerBatchReusesCapacityAndIgnoresStaleTailPlans() {
        try (var accountBook = new AccountBook()) {
            var identities = new IdIndex();
            int symbol = identities.symbolId("1");
            accountBook.setMetadata(ProductLine.LINEAR_PERPETUAL, 0);
            accountBook.registerInstrument(instrument());
            var event = new TradeSettlement();
            var storage = event.batchStorage(20);
            long userId = 21;
            long laneMask = accountBook.topology().accountLaneMask(userId);
            storage.plans[0].buildDirectNativeCancellation(
                    1,
                    userId,
                    11,
                    nativeResult(CommandResultCode.SUCCESS, symbol, 1, List.of()),
                    accountBook);
            storage.plans[1].buildDirectNativeCancellation(
                    99,
                    userId,
                    12,
                    nativeResult(CommandResultCode.SUCCESS, symbol, 99, List.of()),
                    accountBook);
            storage.instruments[0] = instrument();
            assertThat(event.batchStorage(1)).isSameAs(storage);
            storage.admittedOrders[0] = order(11, userId, symbol, CoreOrderSide.BUY, 1);
            var commandId = new java.util.UUID(1, 2);
            event.prepareDirect(
                    1, laneMask, 1, 1, commandId, 0, accountBook, identities, 1, List.of(), null);
            event.reserveMatcherPublication();
            event.publishDirectNativeResult(
                    nativeResult(CommandResultCode.SUCCESS, symbol, 1, List.of()),
                    1,
                    1,
                    2,
                    11,
                    1,
                    0);
            assertThat(event.planCount()).isOne();
            assertThat(event.plan(0).coreSequence()).isEqualTo(1);
            assertThatThrownBy(() -> event.plan(1)).isInstanceOf(IndexOutOfBoundsException.class);
        }
    }

    /** 同一原生计划槽在成交、撤单、成交之间复用，不保留旧订单或撤单前缀。 */
    @Test
    void singleCommandSlotReusesPlanWithoutLeakingPriorOrdersOrCancellations() {
        try (var accountBook = new AccountBook()) {
            var identities = new IdIndex();
            int symbol = identities.symbolId("1");
            var taker = order(11, 21, symbol, CoreOrderSide.BUY, 3);
            var slot = new TradeSettlementPlan();
            slot.buildDirectNative(
                    1,
                    taker,
                    instrument(),
                    nativeResult(
                            CommandResultCode.SUCCESS,
                            symbol,
                            1,
                            List.of(MatcherEventFixtures.trade(10, 20, 100, 3, false, false))),
                    accountBook);
            long[] cancellations = {12};
            slot.acceptedPreCancellations(cancellations, 1);
            cancellations[0] = 999;
            assertThat(slot.preCancellationOrderId(0)).isEqualTo(12);
            slot.clearReferences();
            assertThat(slot.matcherEventCount()).isZero();
            assertThat(slot.preCancellationCount()).isZero();
            slot.buildDirectNativeCancellation(
                    2,
                    21,
                    22,
                    nativeResult(CommandResultCode.SUCCESS, symbol, 2, List.of()),
                    accountBook);
            assertThat(slot.orderCount()).isOne();
            assertThat(slot.orderId(0)).isEqualTo(22);
            assertThat(slot.tradeCount()).isZero();
            assertThat(slot.matcherEventCount()).isZero();
            slot.buildDirectNative(
                    3,
                    taker,
                    instrument(),
                    nativeResult(
                            CommandResultCode.SUCCESS,
                            symbol,
                            3,
                            List.of(MatcherEventFixtures.trade(10, 20, 100, 1, false, false))),
                    accountBook);
            assertThat(slot.coreSequence()).isEqualTo(3);
            assertThat(slot.orderCount()).isEqualTo(2);
            assertThat(slot.orderId(0)).isEqualTo(11);
            assertThat(slot.orderId(1)).isEqualTo(10);
            assertThat(slot.tradeCount()).isOne();
            assertThat(slot.preCancellationCount()).isZero();
        }
    }

    /** 原生单项构建直接填充既有计划槽，保存 taker、maker 身份和成交数。 */
    @Test
    void nativeSingleItemUsesPooledPlanForTakerAndMaker() {
        try (var accountBook = new AccountBook()) {
            var identities = new IdIndex();
            int symbol = identities.symbolId("1");
            var slot = new TradeSettlementPlan();
            slot.buildDirectNative(
                    1,
                    order(11, 21, symbol, CoreOrderSide.BUY, 3),
                    instrument(),
                    nativeResult(
                            CommandResultCode.SUCCESS,
                            symbol,
                            1,
                            List.of(MatcherEventFixtures.trade(10, 20, 100, 3, false, false))),
                    accountBook);
            assertThat(slot.orderCount()).isEqualTo(2);
            assertThat(slot.orderId(0)).isEqualTo(11);
            assertThat(slot.orderId(1)).isEqualTo(10);
            assertThat(slot.tradeCount()).isOne();
        }
    }

    /** 原语订单前缀在计划清空后失效，复用时只暴露新一代有效数量。 */
    @Test
    void primitiveOrderPrefixTracksClearAndReuse() {
        try (var accountBook = new AccountBook()) {
            var slot = new TradeSettlementPlan();
            slot.buildDirectNativeCancellation(
                    1,
                    21,
                    11,
                    nativeResult(CommandResultCode.SUCCESS, 1, 1, List.of()),
                    accountBook);
            assertThat(slot.orderCount()).isOne();
            assertThat(slot.orderId(0)).isEqualTo(11);
            slot.clearReferences();
            assertThat(slot.orderCount()).isZero();
            slot.buildDirectNativeCancellation(
                    2,
                    21,
                    22,
                    nativeResult(CommandResultCode.SUCCESS, 1, 2, List.of()),
                    accountBook);
            assertThat(slot.orderCount()).isOne();
            assertThat(slot.orderId(0)).isEqualTo(22);
        }
    }

    /** 保留替换撤单在前，只复制已接受的撤单前缀，忽略缓冲尾部。 */
    @Test
    void acceptedCancellationsAppendInExecutionOrderAndIgnoreUnusedTail() {
        try (var accountBook = new AccountBook()) {
            var slot = new TradeSettlementPlan();
            slot.buildDirectNativeCancellation(
                    1,
                    21,
                    11,
                    nativeResult(CommandResultCode.SUCCESS, 1, 1, List.of()),
                    accountBook);
            slot.acceptedReplacementCancellation(10);
            long[] cancellations = {11, 13, 999};
            slot.acceptedPreCancellations(cancellations, 2);
            cancellations[0] = 888;
            assertThat(slot.preCancellationCount()).isEqualTo(3);
            assertThat(slot.preCancellationOrderId(0)).isEqualTo(10);
            assertThat(slot.preCancellationOrderId(1)).isEqualTo(11);
            assertThat(slot.preCancellationOrderId(2)).isEqualTo(13);
            slot.clearReferences();
            assertThat(slot.preCancellationCount()).isZero();
        }
    }

    /** 单笔或重复成交超过 taker 总剩余量都在构建时拒绝，不修改账户权威订单。 */
    @Test
    void nativeFactsRejectSingleAndRepeatedTakerOverfillBeforeLaneApplication() {
        try (var accountBook = new AccountBook()) {
            var identities = new IdIndex();
            int symbol = identities.symbolId("1");
            accountBook.setMetadata(ProductLine.LINEAR_PERPETUAL, 0);
            accountBook.registerInstrument(instrument());
            var maker = order(10, 20, symbol, CoreOrderSide.SELL, 5);
            var taker = order(11, 21, symbol, CoreOrderSide.BUY, 3);
            accountBook.putOrder(maker);
            accountBook.putOrder(taker);
            var slot = new TradeSettlementPlan();
            assertThatThrownBy(() ->
                            slot.buildDirectNative(
                                    1,
                                    taker,
                                    instrument(),
                                    nativeResult(
                                            CommandResultCode.SUCCESS,
                                            symbol,
                                            1,
                                            List.of(
                                                    MatcherEventFixtures.trade(
                                                            10, 20, 100, 4, false, false))),
                                    accountBook))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("exceeds admitted taker quantity");
            assertThatThrownBy(() ->
                            slot.buildDirectNative(
                                    1,
                                    taker,
                                    instrument(),
                                    nativeResult(
                                            CommandResultCode.SUCCESS,
                                            symbol,
                                            1,
                                            List.of(
                                                    MatcherEventFixtures.trade(
                                                            10, 20, 100, 2, false, false),
                                                    MatcherEventFixtures.trade(
                                                            10, 20, 100, 2, false, false))),
                                    accountBook))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("exceeds admitted taker quantity");
            slot.buildDirectNative(
                    1,
                    taker,
                    instrument(),
                    nativeResult(
                            CommandResultCode.SUCCESS,
                            symbol,
                            1,
                            List.of(MatcherEventFixtures.trade(10, 20, 100, 3, false, false))),
                    accountBook);
            assertThat(slot.tradeCount()).isOne();
            assertThat(accountBook.order(10)).isSameAs(maker);
            assertThat(accountBook.order(11)).isSameAs(taker);
            assertThat(maker.remainingQuantitySteps()).isEqualTo(5);
            assertThat(taker.remainingQuantitySteps()).isEqualTo(3);
        }
    }

    /**
     * 构造固定规范币对、价格一百的开放全仓净持仓限价单，用于结算计划输入。
     *
     * @param id 测试订单编号
     * @param user 测试订单所属用户编号
     * @param instrumentId 测试币对的运行时稠密编号
     * @param side 测试订单买卖方向
     * @param qty 测试订单总量及初始剩余量
     */
    private static Order order(long id, long user, int instrumentId, CoreOrderSide side, long qty) {
        return new Order(
                id,
                user,
                instrumentId,
                instrument(),
                side,
                100,
                false,
                CoreMarginMode.CROSS,
                CorePositionSide.NET,
                CoreOrderType.LIMIT,
                CoreTimeInForce.GTC,
                0,
                0,
                qty,
                0,
                qty,
                false);
    }

    /**
     * 构造测试用原生结果，命令类型固定为 PLACE_ORDER；结果码和事件由用例指定，不实际运行撮合。
     *
     * @param code 测试期望的原生接受或拒绝结果码
     * @param instrumentId 测试币对的运行时稠密编号
     * @param sequence 关联结果的 Core 序号
     * @param events 测试输入的原生撮合事件列表
     */
    private static MatcherResult nativeResult(
            CommandResultCode code,
            int instrumentId,
            long sequence,
            List<MatcherResult.MatcherEvent> events) {
        return new MatcherResult(
                sequence,
                OrderCommandType.PLACE_ORDER,
                sequence,
                instrumentId,
                100,
                1,
                100,
                OrderAction.BID,
                OrderType.GTC,
                21,
                1_000,
                0,
                code,
                events,
                new MatcherResult.MarketData(List.of(), List.of(), 0, 0));
    }

    /** 返回所有本文件订单共用的规范 U 本位永续币对对象，便于校验对象身份。 */
    private static CoreInstrument instrument() {
        return INSTRUMENT;
    }

    private static boolean collect(AccountBook accountBook, TradeSettlement event) {
        if (!accountBook.pollMatcherFinancialSettlement(event)) return false;
        return accountBook.collectMatcherSettlement(event, null, null, null);
    }
}
