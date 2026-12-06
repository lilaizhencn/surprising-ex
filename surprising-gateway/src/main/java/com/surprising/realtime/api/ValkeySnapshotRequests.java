package com.surprising.realtime.api;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import org.springframework.data.redis.core.StringRedisTemplate;

public final class ValkeySnapshotRequests {
    private final StringRedisTemplate redis;

    public ValkeySnapshotRequests(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * Rate-limit recovery snapshots outside Core; absolute deltas remain the ordinary update path.
     */
    public boolean claim(ProductLine product, long user) {
        return Boolean.TRUE.equals(
                redis.opsForValue()
                        .setIfAbsent(
                                claimKey(product, user), "1", java.time.Duration.ofSeconds(5)));
    }

    public void releaseClaim(ProductLine product, long user) {
        redis.delete(claimKey(product, user));
    }

    private static String claimKey(ProductLine product, long user) {
        return "rt:refresh-sent:{" + product.name() + ":" + user + "}";
    }

    public void renew(ProductLine product, long user, long expiresAt) {
        Guards.rejectIf(product == null || user <= 0, "invalid snapshot identity");
        redis.opsForZSet().add("rt:refresh:" + product.name(), Long.toString(user), expiresAt);
    }

    public void renewBook(ProductLine product, String instrumentId, long expiresAt) {
        Guards.rejectIf(
                !com.surprising.product.api.utils.InstrumentIds.valid(instrumentId),
                "invalid book instrumentId");
        redis.opsForZSet().add("rt:books:" + product.name(), instrumentId, expiresAt);
    }

    public Set<String> books(ProductLine product, long now, long offset, int limit) {
        String key = "rt:books:" + product.name();
        redis.opsForZSet().removeRangeByScore(key, 0, now);
        var symbols =
                redis.opsForZSet()
                        .rangeByScore(key, now + 1, Double.POSITIVE_INFINITY, offset, limit);
        return Objects.requireNonNullElse(symbols, Set.of());
    }

    public Set<String> active(ProductLine product, long now, long offset, int limit) {
        String key = "rt:refresh:" + product.name();
        redis.opsForZSet().removeRangeByScore(key, 0, now);
        var users =
                redis.opsForZSet()
                        .rangeByScore(key, now + 1, Double.POSITIVE_INFINITY, offset, limit);
        return Objects.requireNonNullElse(users, Set.of());
    }
}
