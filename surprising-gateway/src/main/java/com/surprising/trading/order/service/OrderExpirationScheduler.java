package com.surprising.trading.order.service;

import com.surprising.aeron.protocol.CancelOrderCommand;
import com.surprising.aeron.protocol.CoreMessageType;
import com.surprising.aeron.protocol.TradingCommandCodec;
import com.surprising.trading.order.config.TradingOrderProperties;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * GTD / DAY 订单定时过期撤单调度器：不改动 Core 确定性二进制快照协议，
 * 在 Gateway 侧追踪带有到期时间戳的挂单并持久化到 Valkey，到期后自动向 Core 发送幂等撤单命令。
 */
@Component
@Slf4j
public class OrderExpirationScheduler {
    public record ExpiringOrder(long userId, long orderId, long expireTimeEpochMs) {}

    private final ConcurrentHashMap<Long, ExpiringOrder> tracked = new ConcurrentHashMap<>();
    private final OrderAeronGateway orderAeron;
    private final StringRedisTemplate redis;
    private final TradingOrderProperties orderProperties;

    public OrderExpirationScheduler(OrderAeronGateway orderAeron) {
        this(orderAeron, null, null);
    }

    @Autowired
    public OrderExpirationScheduler(
            @Autowired(required = false) OrderAeronGateway orderAeron,
            @Autowired(required = false) StringRedisTemplate redis,
            @Autowired(required = false) TradingOrderProperties orderProperties) {
        this.orderAeron = orderAeron;
        this.redis = redis;
        this.orderProperties = orderProperties;
    }

    private String redisKey() {
        String product =
                orderProperties != null && orderProperties.getProductLine() != null
                        ? orderProperties.getProductLine().name()
                        : "DEFAULT";
        return "surprising:expiring-orders:" + product;
    }

    @PostConstruct
    void hydrateFromValkey() {
        if (redis == null) {
            return;
        }
        try {
            Map<Object, Object> entries = redis.opsForHash().entries(redisKey());
            if (entries == null || entries.isEmpty()) {
                return;
            }
            int restored = 0;
            for (Map.Entry<Object, Object> entry : entries.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                try {
                    long orderId = Long.parseLong(String.valueOf(entry.getKey()));
                    String[] parts = String.valueOf(entry.getValue()).split(":");
                    if (parts.length == 2) {
                        long userId = Long.parseLong(parts[0]);
                        long expireMs = Long.parseLong(parts[1]);
                        if (userId > 0 && orderId > 0 && expireMs > 0) {
                            tracked.put(orderId, new ExpiringOrder(userId, orderId, expireMs));
                            restored++;
                        }
                    }
                } catch (RuntimeException ignored) {
                    // Ignore malformed legacy entry
                }
            }
            if (restored > 0) {
                log.info("Restored {} expiring GTD/DAY orders from Valkey ({})", restored, redisKey());
            }
        } catch (Exception ex) {
            log.warn("Failed to hydrate expiring orders from Valkey: {}", ex.getMessage());
        }
    }

    public void register(long userId, long orderId, Long expireTimeEpochMs) {
        if (userId <= 0 || orderId <= 0 || expireTimeEpochMs == null || expireTimeEpochMs <= 0) {
            return;
        }
        tracked.put(orderId, new ExpiringOrder(userId, orderId, expireTimeEpochMs));
        if (redis != null) {
            try {
                redis.opsForHash()
                        .put(redisKey(), Long.toString(orderId), userId + ":" + expireTimeEpochMs);
            } catch (Exception ex) {
                log.warn("Failed to persist expiring order {} to Valkey: {}", orderId, ex.getMessage());
            }
        }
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
                if (redis != null) {
                    try {
                        redis.opsForHash().delete(redisKey(), Long.toString(item.orderId()));
                    } catch (Exception ignored) {
                    }
                }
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
