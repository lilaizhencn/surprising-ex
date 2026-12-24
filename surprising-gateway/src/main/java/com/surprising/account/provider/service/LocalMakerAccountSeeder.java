package com.surprising.account.provider.service;

import com.surprising.account.api.model.GatewayAccountModels.BalanceAdjustmentRequest;
import com.surprising.account.provider.config.AccountProperties;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.GatewayTradingModels.FeeScheduleUpsertRequest;
import com.surprising.trading.api.model.TradingApiModels.FeeScheduleSourceType;
import com.surprising.trading.api.model.TradingApiModels.FeeScheduleStatus;
import com.surprising.trading.order.service.TradingFeeService;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 本地环境自动为固定做市账号注入充足测试资金与 0 手续费策略（支持每次启动清理 Aeron 后自动补齐）。 */
@Component
@Profile("local")
@Slf4j
@RequiredArgsConstructor
public class LocalMakerAccountSeeder implements SmartInitializingSingleton {
    private static final long USDT_TARGET_UNITS = 1_000_000_000_000_000L; // 10,000,000 USDT (1e8)
    private static final long USDT_MIN_THRESHOLD = 100_000_000_000_000L; // 1,000,000 USDT
    private static final long MAKER_FEE_SCHEDULE_ID_BASE = 900_000_000L;

    private record SeedTarget(long userId, String asset, long targetUnits, long minThreshold) {}

    private static final long TESTUSER_USDT_TARGET_UNITS =
            10_000_000_000_000L; // 100,000 USDT (1e8)
    private static final long TESTUSER_USDT_MIN_THRESHOLD = 1_000_000_000_000L; // 10,000 USDT
    private static final List<SeedTarget> PERP_TARGETS =
            List.of(
                    new SeedTarget(7L, "USDT", USDT_TARGET_UNITS, USDT_MIN_THRESHOLD),
                    new SeedTarget(101L, "USDT", USDT_TARGET_UNITS, USDT_MIN_THRESHOLD),
                    new SeedTarget(102L, "USDT", USDT_TARGET_UNITS, USDT_MIN_THRESHOLD),
                    new SeedTarget(103L, "USDT", USDT_TARGET_UNITS, USDT_MIN_THRESHOLD));
    private static final long ETH_TARGET_UNITS =
            8_000_000_000_000_000_000L; // 8 ETH (1e18, within Long.MAX_VALUE)
    private static final long ETH_MIN_THRESHOLD = 1_000_000_000_000_000_000L; // 1 ETH
    private static final List<SeedTarget> SPOT_TARGETS =
            List.of(
                    new SeedTarget(
                            7L, "USDT", TESTUSER_USDT_TARGET_UNITS, TESTUSER_USDT_MIN_THRESHOLD),
                    new SeedTarget(7L, "BTC", 100_000_000L, 10_000_000L), // 1 BTC (1e8)
                    new SeedTarget(
                            7L,
                            "ETH",
                            5_000_000_000_000_000_000L,
                            500_000_000_000_000_000L), // 5 ETH (1e18)
                    new SeedTarget(7L, "SOL", 10_000_000_000L, 1_000_000_000L), // 100 SOL (1e8)
                    new SeedTarget(201L, "USDT", USDT_TARGET_UNITS, USDT_MIN_THRESHOLD),
                    new SeedTarget(201L, "BTC", 10_000_000_000L, 1_000_000_000L), // 100 BTC (1e8)
                    new SeedTarget(202L, "USDT", USDT_TARGET_UNITS, USDT_MIN_THRESHOLD),
                    new SeedTarget(202L, "ETH", ETH_TARGET_UNITS, ETH_MIN_THRESHOLD),
                    new SeedTarget(203L, "USDT", USDT_TARGET_UNITS, USDT_MIN_THRESHOLD),
                    new SeedTarget(
                            203L, "SOL", 1_000_000_000_000L, 100_000_000_000L) // 10,000 SOL (1e8)
                    );
    private final AccountProperties properties;
    private final AccountAeronGateway aeron;
    private final AccountCommandGateway commandGateway;
    private final ObjectProvider<TradingFeeService> tradingFeeServiceProvider;

    @Override
    public void afterSingletonsInstantiated() {
        ProductLine product = properties.getProductLine();
        List<SeedTarget> targets =
                switch (product) {
                    case LINEAR_PERPETUAL -> PERP_TARGETS;
                    case SPOT -> SPOT_TARGETS;
                    default -> List.of();
                };
        if (targets.isEmpty()) {
            return;
        }
        Thread.ofVirtual()
                .name("local-maker-seeder-" + product.name().toLowerCase())
                .start(() -> seedWithRetry(product, targets));
    }

    private void seedWithRetry(ProductLine product, List<SeedTarget> targets) {
        for (int attempt = 1; attempt <= 60; attempt++) {
            try {
                for (SeedTarget target : targets) {
                    long available = availableUnits(target.userId(), target.asset());
                    if (available < target.minThreshold()) {
                        long delta = target.targetUnits() - available;
                        String ref =
                                "local-auto-seed-"
                                        + product.name().toLowerCase()
                                        + "-"
                                        + target.userId()
                                        + "-"
                                        + target.asset().toLowerCase()
                                        + "-"
                                        + System.currentTimeMillis();
                        commandGateway.adjustBalance(
                                new BalanceAdjustmentRequest(
                                        target.userId(),
                                        target.asset(),
                                        delta,
                                        ref,
                                        "local maker auto seed"),
                                "3",
                                "system_admin");
                        log.info(
                                "Auto-seeded local maker account productLine={} userId={} asset={}"
                                        + " deltaUnits={}",
                                product,
                                target.userId(),
                                target.asset(),
                                delta);
                    }
                }
                seedZeroFeeSchedules(product, targets);
                return;
            } catch (Exception ex) {
                log.warn(
                        "Local maker seeder attempt {} failed for {}: {}",
                        attempt,
                        product,
                        ex.getMessage());
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        log.warn("Local maker seeder did not complete within 60 attempts for {}", product);
    }

    private void seedZeroFeeSchedules(ProductLine product, List<SeedTarget> targets) {
        TradingFeeService feeService = tradingFeeServiceProvider.getIfAvailable();
        if (feeService == null) {
            return;
        }
        Set<Long> userIds = new LinkedHashSet<>();
        for (SeedTarget target : targets) {
            userIds.add(target.userId());
        }
        long productOffset = (long) product.ordinal() * 100_000L;
        for (Long userId : userIds) {
            long scheduleId = MAKER_FEE_SCHEDULE_ID_BASE + productOffset + userId;
            feeService.upsertSchedule(
                    new FeeScheduleUpsertRequest(
                            scheduleId,
                            product,
                            userId,
                            null,
                            0L,
                            0L,
                            FeeScheduleSourceType.MARKET_MAKER,
                            "MARKET_MAKER",
                            "market maker zero fee schedule",
                            FeeScheduleStatus.ACTIVE,
                            Instant.ofEpochMilli(1_000L),
                            null));
            log.info(
                    "Ensured zero-fee schedule productLine={} userId={} feeScheduleId={}",
                    product,
                    userId,
                    scheduleId);
        }
    }

    private long availableUnits(long userId, String asset) {
        CoreUserStateView state = aeron.userState(userId);
        if (state == null || state.balances() == null) {
            return 0L;
        }
        for (CoreBalanceView balance : state.balances()) {
            if (asset.equalsIgnoreCase(balance.asset())) {
                return balance.availableUnits();
            }
        }
        return 0L;
    }
}
