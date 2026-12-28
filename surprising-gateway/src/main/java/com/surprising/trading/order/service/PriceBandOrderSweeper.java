package com.surprising.trading.order.service;

import com.surprising.aeron.protocol.CancelOrderCommand;
import com.surprising.aeron.protocol.CoreMessageType;
import com.surprising.aeron.protocol.CoreOrderStateView;
import com.surprising.aeron.protocol.TradingCommandCodec;
import com.surprising.trading.api.utils.Guards;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 标记价偏离保护带自动清扫器：当标记价发生剧烈波动时，清扫超出保护带的非减仓挂单，
 * 始终保留 reduceOnly 减仓单以避免阻断用户风控平仓。
 */
@Component
@Slf4j
public class PriceBandOrderSweeper {
    public static final long DEFAULT_PRICE_BAND_BPS = 500L; // 5%

    private final OrderAeronGateway orderAeron;

    @Autowired
    public PriceBandOrderSweeper(@Autowired(required = false) OrderAeronGateway orderAeron) {
        this.orderAeron = orderAeron;
    }

    /**
     * 判断挂单是否超出标记价偏离保护带：
     * - reduceOnly 减仓单永不清扫；
     * - 买单价格高于 mark * (1 + band) 或卖单价格低于 mark * (1 - band) 视为超偏离增仓挂单。
     */
    public static boolean shouldSweep(
            CoreOrderStateView order, long markPriceTicks, long priceBandBps) {
        if (order == null
                || order.reduceOnly()
                || markPriceTicks <= 0
                || priceBandBps <= 0
                || order.priceTicks() <= 0) {
            return false;
        }
        long upper =
                Math.addExact(
                        markPriceTicks,
                        Math.multiplyExact(markPriceTicks, priceBandBps) / 10_000L);
        long lower =
                Math.max(
                        1L,
                        Math.subtractExact(
                                markPriceTicks,
                                Math.multiplyExact(markPriceTicks, priceBandBps) / 10_000L));
        return switch (order.side()) {
            case BUY -> order.priceTicks() > upper;
            case SELL -> order.priceTicks() < lower;
        };
    }

    /** 扫描指定标的的活跃挂单并撤销超出保护带的非减仓挂单，返回成功提交撤单的订单 ID 列表。 */
    public List<Long> sweepInstrument(
            String instrumentId, long markPriceTicks, long priceBandBps, int maxOrders) {
        Guards.requireNonBlank(instrumentId, "instrumentId is required");
        if (orderAeron == null || markPriceTicks <= 0 || priceBandBps <= 0 || maxOrders <= 0) {
            return List.of();
        }
        List<CoreOrderStateView> openOrders = orderAeron.lifecycleOpenOrders(instrumentId, maxOrders);
        List<Long> swept = new ArrayList<>();
        for (CoreOrderStateView order : openOrders) {
            if (!shouldSweep(order, markPriceTicks, priceBandBps)) {
                continue;
            }
            try {
                orderAeron.commandOutcome(
                        CoreMessageType.CANCEL_ORDER,
                        UUID.randomUUID(),
                        order.userId(),
                        TradingCommandCodec.encodeCancelOrder(
                                new CancelOrderCommand(order.orderId())));
                swept.add(order.orderId());
            } catch (RuntimeException ex) {
                log.debug(
                        "Price-band sweep cancel skipped: instrumentId={} orderId={} err={}",
                        instrumentId,
                        order.orderId(),
                        ex.getMessage());
            }
        }
        return swept;
    }
}
