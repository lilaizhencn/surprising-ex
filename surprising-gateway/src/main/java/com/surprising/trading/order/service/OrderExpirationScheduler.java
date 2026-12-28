package com.surprising.trading.order.service;

import com.surprising.aeron.protocol.CancelOrderCommand;
import com.surprising.aeron.protocol.CoreMessageType;
import com.surprising.aeron.protocol.TradingCommandCodec;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * GTD / DAY 订单定时过期撤单调度器：不改动 Core 确定性二进制快照协议，
 * 在 Gateway 侧追踪带有到期时间戳的挂单，到期后自动向 Core 发送幂等撤单命令。
 */
@Component
@Slf4j
public class OrderExpirationScheduler {
    public record ExpiringOrder(long userId, long orderId, long expireTimeEpochMs) {}

    private final ConcurrentHashMap<Long, ExpiringOrder> tracked = new ConcurrentHashMap<>();
    private final OrderAeronGateway orderAeron;

    @Autowired
    public OrderExpirationScheduler(@Autowired(required = false) OrderAeronGateway orderAeron) {
        this.orderAeron = orderAeron;
    }

    public void register(long userId, long orderId, Long expireTimeEpochMs) {
        if (userId <= 0 || orderId <= 0 || expireTimeEpochMs == null || expireTimeEpochMs <= 0) {
            return;
        }
        tracked.put(orderId, new ExpiringOrder(userId, orderId, expireTimeEpochMs));
    }

    public int trackedCount() {
        return tracked.size();
    }

    @Scheduled(fixedDelayString = "${surprising.order.expiration-poll-ms:1000}")
    public List<Long> sweepExpired() {
        return sweepExpired(System.currentTimeMillis());
    }

    public List<Long> sweepExpired(long nowEpochMs) {
        if (tracked.isEmpty() || orderAeron == null) {
            return List.of();
        }
        List<Long> canceled = new ArrayList<>();
        for (var entry : tracked.entrySet()) {
            ExpiringOrder item = entry.getValue();
            if (item.expireTimeEpochMs() > nowEpochMs) {
                continue;
            }
            if (tracked.remove(entry.getKey(), item)) {
                try {
                    orderAeron.commandOutcome(
                            CoreMessageType.CANCEL_ORDER,
                            UUID.randomUUID(),
                            item.userId(),
                            TradingCommandCodec.encodeCancelOrder(
                                    new CancelOrderCommand(item.orderId())));
                    canceled.add(item.orderId());
                } catch (RuntimeException ex) {
                    log.debug(
                            "GTD/DAY expiration cancel skipped (already filled/canceled): orderId={} err={}",
                            item.orderId(),
                            ex.getMessage());
                }
            }
        }
        return canceled;
    }
}
