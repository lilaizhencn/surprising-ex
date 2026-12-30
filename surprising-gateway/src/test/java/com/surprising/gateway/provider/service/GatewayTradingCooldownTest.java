package com.surprising.gateway.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

import com.surprising.gateway.provider.config.GatewayLimitProperties;
import com.surprising.gateway.provider.config.GatewayLimitProperties.Group;
import com.surprising.product.api.ProductLine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class GatewayTradingCooldownTest {

    @Test
    @SuppressWarnings("unchecked")
    void activeCooldownBlocksTradingWritesImmediatelyButAllowsReads() {
        var redis = mock(StringRedisTemplate.class);
        var props = new GatewayLimitProperties();
        var limits = new GatewayRequestLimits(redis, props, new SimpleMeterRegistry());

        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenAnswer(
                        inv -> {
                            List<String> keys = inv.getArgument(1);
                            if (keys.getFirst().endsWith("cooldown:trading")) {
                                return 25_000L;
                            }
                            return 0L;
                        });

        assertThatThrownBy(
                        () ->
                                limits.checkUser(
                                        42L, null, Group.ORDER, ProductLine.LINEAR_PERPETUAL, 1))
                .isInstanceOf(GatewayRequestLimits.Rejection.class)
                .satisfies(
                        ex -> {
                            var rej = (GatewayRequestLimits.Rejection) ex;
                            assertThat(rej.reason())
                                    .isEqualTo(GatewayRequestLimits.Reason.RATE_LIMITED);
                            assertThat(rej.group()).isEqualTo("TRADING_COOLDOWN");
                            assertThat(rej.retryAfterSeconds()).isEqualTo(25L);
                        });

        // READ group must bypass trading cooldown
        limits.checkUser(42L, null, Group.READ, ProductLine.LINEAR_PERPETUAL, 1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void repeatedRateLimitRejectionsAutoTriggerProgressiveCooldown() {
        var redis = mock(StringRedisTemplate.class);
        var props = new GatewayLimitProperties();
        var limits = new GatewayRequestLimits(redis, props, new SimpleMeterRegistry());

        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenAnswer(
                        inv -> {
                            List<String> keys = inv.getArgument(1);
                            String first = keys.getFirst();
                            if (first.endsWith("cooldown:trading")) {
                                return 0L;
                            }
                            if (first.endsWith("abuse:trading:strikes")) {
                                return 30_000L;
                            }
                            return 500L;
                        });

        assertThatThrownBy(
                        () ->
                                limits.checkUser(
                                        99L, null, Group.CANCEL, ProductLine.LINEAR_PERPETUAL, 1))
                .isInstanceOf(GatewayRequestLimits.Rejection.class)
                .satisfies(
                        ex -> {
                            var rej = (GatewayRequestLimits.Rejection) ex;
                            assertThat(rej.group()).isEqualTo("TRADING_COOLDOWN");
                            assertThat(rej.retryAfterSeconds()).isEqualTo(30L);
                        });
    }
}
