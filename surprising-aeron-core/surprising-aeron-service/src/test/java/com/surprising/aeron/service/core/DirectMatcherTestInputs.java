package com.surprising.aeron.service.core;

import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.PlaceOrderCommand;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.matcher.*;
import com.surprising.aeron.service.matcher.OrderBookEngine;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.order.Order;
import com.surprising.aeron.service.order.ResolvedPlaceOrder;
import com.surprising.aeron.service.settlement.TradeSettlement;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.UUID;

/**
 * 订单簿与撮合证据测试的输入辅助：用真实预留的 Direct
 * 发布槽接入适配器。临时运行时在返回前关闭，返回事件供订单簿、证据断言使用；账户资金结算由其他运行时测试覆盖，不能据此当作已完成资金提交。
 */
public final class DirectMatcherTestInputs {
    /** 禁止实例化，仅提供测试输入构造方法。 */
    private DirectMatcherTestInputs() {}

    /** 测试直接准备真实准入输入，生产 Matcher 不再维护另一种最小订单 DTO。 */
    public static ResolvedPlaceOrder order(
            ProductLine product,
            long orderId,
            String instrumentId,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide side,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType type,
            CoreTimeInForce timeInForce,
            long price,
            long quantity) {
        var instrument =
                CoreInstrument.from(
                        product,
                        CoreStateTestFixtures.instrument(
                                product,
                                instrumentId,
                                "BTC",
                                "USDT",
                                CoreStateTestFixtures.settleAsset(product)));
        var intent =
                new PlaceOrderCommand(
                        orderId,
                        instrumentId,
                        side,
                        type
                                        == com.surprising.aeron.protocol.CoreProtocolModels
                                                .CoreOrderType.MARKET
                                ? 0
                                : price,
                        quantity,
                        false,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        type,
                        timeInForce,
                        timeInForce == CoreTimeInForce.GTX,
                        "");
        boolean spot = product == ProductLine.SPOT;
        String asset =
                spot && side == com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide.SELL
                        ? instrument.baseAsset()
                        : instrument.settleAsset();
        return new ResolvedPlaceOrder(
                intent,
                instrument,
                0,
                price,
                price,
                price,
                0,
                0,
                spot ? ReservationKind.SPOT_ASSET : ReservationKind.DERIVATIVE_MARGIN,
                asset,
                0,
                0);
    }

    /**
     * 不带前置撤单列表地准备普通 Direct 下单槽，尚未调用适配器撮合。
     *
     * @param adapter 本测试持有的确定性 Matcher 适配器
     * @param sequence 本次撮合输入对应的 Core 序号
     * @param commandId 用于撮合证据核对的原命令 UUID
     * @param timestamp 本次输入使用的固定业务时间
     * @param userId 本次订单或撤单所属用户
     * @param order 已构造的 Matcher 订单输入，本辅助按它的标的及数量准备路由
     */
    public static TradeSettlement preparePlace(
            OrderBookEngine adapter,
            long sequence,
            UUID commandId,
            long timestamp,
            long userId,
            ResolvedPlaceOrder order) {
        return preparePlace(adapter, sequence, commandId, timestamp, userId, order, List.of());
    }

    /**
     * 在临时冷运行时注册与输入产品线及标的一致的合约，构造准入订单及全部账户 Lane 路由，准备并保留 Matcher 发布槽后返回；不执行账户资金结算。
     *
     * @param adapter 本测试持有的确定性 Matcher 适配器
     * @param sequence 本次撮合输入对应的 Core 序号
     * @param commandId 用于撮合证据核对的原命令 UUID
     * @param timestamp 本次输入使用的固定业务时间
     * @param userId 本次订单或撤单所属用户
     * @param order 已构造的 Matcher 订单输入，本辅助按它的标的及数量准备路由
     * @param cancellations 本次新单之前需要记录的既有撤单 ID 清单
     */
    public static TradeSettlement preparePlace(
            OrderBookEngine adapter,
            long sequence,
            UUID commandId,
            long timestamp,
            long userId,
            ResolvedPlaceOrder order,
            List<Long> cancellations) {
        try (/* 仅用于准备真实 Direct 事件槽的临时冷运行时，返回前自动关闭 */ var accountBook = new AccountBook()) {
            // 局部资产和标的身份表，供事件路由准备使用
            var identities = new IdIndex();
            var instrument = order.instrument();
            var product = instrument.contractType().productLine();
            accountBook.setMetadata(product, 0);
            accountBook.registerInstrument(instrument);
            // 为事件准备的 OPEN 准入订单，数量、方向和订单类型沿用输入
            var admitted =
                    new Order(
                            order.orderId(),
                            product,
                            userId,
                            identities.symbolId(order.instrumentId()),
                            instrument,
                            order.side(),
                            order.matchingPriceTicks(),
                            order.quantitySteps(),
                            0,
                            order.quantitySteps(),
                            false,
                            CoreMarginMode.CROSS,
                            CorePositionSide.NET,
                            order.orderType(),
                            order.timeInForce(),
                            order.timeInForce() == CoreTimeInForce.GTX,
                            "",
                            commandId,
                            0,
                            0,
                            0,
                            timestamp,
                            timestamp,
                            0,
                            CoreOrderStatus.OPEN,
                            1);
            // 当前拓扑全部账户 Lane 的位图，六十四 Lane 时用负一表示所有位
            long lanes =
                    accountBook.topology().accountLaneCount() == 64
                            ? -1L
                            : (1L << accountBook.topology().accountLaneCount()) - 1;
            // 已保留 Matcher 发布租约的 Direct 事件，供适配器写入证据及订单簿结果
            var target =
                    accountBook.prepareDirectMatcherSettlement(
                            sequence,
                            lanes,
                            admitted,
                            null,
                            1,
                            commandId,
                            adapter.matcherShardId(order.instrumentId()),
                            identities,
                            timestamp,
                            0,
                            cancellations,
                            null);
            target.reserveMatcherPublication();
            return target;
        }
    }

    /**
     * 先取得保留发布租约的事件，再按同一标的分片调用适配器 Direct 下单，返回供订单簿与证据断言的事件。
     *
     * @param adapter 本测试持有的确定性 Matcher 适配器
     * @param sequence 本次撮合输入对应的 Core 序号
     * @param commandId 用于撮合证据核对的原命令 UUID
     * @param timestamp 本次输入使用的固定业务时间
     * @param userId 本次订单或撤单所属用户
     * @param order 已构造的 Matcher 订单输入，本辅助按它的标的及数量准备路由
     */
    public static TradeSettlement placeDirect(
            OrderBookEngine adapter,
            long sequence,
            UUID commandId,
            long timestamp,
            long userId,
            ResolvedPlaceOrder order) {
        // 已保留 Matcher 发布租约的 Direct 事件，供适配器写入证据及订单簿结果
        var target = preparePlace(adapter, sequence, commandId, timestamp, userId, order);
        adapter.placeDirect(
                adapter.matcherShardId(order.instrumentId()),
                sequence,
                commandId.getMostSignificantBits(),
                commandId.getLeastSignificantBits(),
                timestamp,
                userId,
                order,
                target);
        return target;
    }

    /**
     * 以订单号作序号、用户与订单号作固定 UUID，并用时间一千简化测试调用。
     *
     * @param adapter 本测试持有的确定性 Matcher 适配器
     * @param userId 本次订单或撤单所属用户
     * @param order 已构造的 Matcher 订单输入，本辅助按它的标的及数量准备路由
     */
    public static TradeSettlement placeDirect(
            OrderBookEngine adapter, long userId, ResolvedPlaceOrder order) {
        return placeDirect(
                adapter, order.orderId(), new UUID(userId, order.orderId()), 1000, userId, order);
    }

    /**
     * 用临时运行时准备并保留 Direct 撤单事件，按标的分片调用适配器撤单后返回；这里只准备订单簿与证据测试，不应用账户资金。
     *
     * @param adapter 本测试持有的确定性 Matcher 适配器
     * @param sequence 本次撮合输入对应的 Core 序号
     * @param commandId 用于撮合证据核对的原命令 UUID
     * @param timestamp 本次输入使用的固定业务时间
     * @param userId 本次订单或撤单所属用户
     * @param orderId 要撤销的原订单号
     * @param instrumentId 原订单所属的永久数字标的文本
     */
    public static TradeSettlement cancelDirect(
            OrderBookEngine adapter,
            long sequence,
            UUID commandId,
            long timestamp,
            long userId,
            long orderId,
            String instrumentId) {
        try (/* 仅用于准备真实 Direct 事件槽的临时冷运行时，返回前自动关闭 */ var accountBook = new AccountBook()) {
            // 已保留 Matcher 发布租约的 Direct 事件，供适配器写入证据及订单簿结果
            var target =
                    accountBook.prepareDirectCancellation(
                            sequence,
                            userId,
                            orderId,
                            commandId,
                            adapter.matcherShardId(instrumentId),
                            new IdIndex(),
                            timestamp,
                            0);
            target.reserveMatcherPublication();
            adapter.cancelDirect(
                    adapter.matcherShardId(instrumentId),
                    sequence,
                    commandId.getMostSignificantBits(),
                    commandId.getLeastSignificantBits(),
                    orderId,
                    timestamp,
                    userId,
                    com.surprising.product.api.utils.InstrumentIds.parse(instrumentId),
                    target);
            return target;
        }
    }
}
