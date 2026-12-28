package com.surprising.liquidation.provider.service;

import com.surprising.derivatives.lifecycle.model.*;
import com.surprising.derivatives.lifecycle.service.LifecycleBusinessSettingsService;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class LiquidationRuntimeConfigService {
    private final LifecycleBusinessSettingsService settings;
    private final LiquidationAeronGateway aeron;

    public Map<String, Object> current() {
        var saved = settings.current();
        var value = saved.settings().liquidation();
        Map<String, Object> coordinator = new LinkedHashMap<>();
        coordinator.put("mode", "AERON_TAKEOVER");
        coordinator.put("delayMs", value.delayMs());
        coordinator.put("workBatchSize", value.workBatchSize());
        coordinator.put("maxPagesPerRun", value.maxPagesPerRun());
        coordinator.put("maxWorkBytes", value.maxWorkBytes());
        var scan = aeron.riskScanControl();
        coordinator.put("riskScanControlVersion", scan.version());
        coordinator.put("riskScanEnabled", scan.enabled());
        coordinator.put("riskScanDelayMs", scan.scanDelayMs());
        coordinator.put("riskScanBatchSize", scan.scanBatchSize());
        Map<String, Object> execution = new LinkedHashMap<>();
        execution.put("enabled", value.enabled());
        execution.put("liquidationFeeRatePpm", value.feeRatePpm());
        execution.put("bookAuctionEnabled", value.bookAuctionEnabled());
        execution.put("bookAuctionPriceBandBps", value.bookAuctionPriceBandBps());
        execution.put("takeoverAccountUserId", value.takeoverAccountUserId());
        return saved.responseEnvelope(Map.of("execution", execution, "coordinator", coordinator));
    }

    public Map<String, Object> update(
            String admin,
            long expectedVersion,
            Boolean enabled,
            Long feeRatePpm,
            Long delayMs,
            Integer workBatchSize,
            Integer maxPagesPerRun,
            Integer maxWorkBytes,
            String reason) {
        return update(
                admin,
                expectedVersion,
                enabled,
                feeRatePpm,
                delayMs,
                workBatchSize,
                maxPagesPerRun,
                maxWorkBytes,
                null,
                null,
                null,
                reason);
    }

    public Map<String, Object> update(
            String admin,
            long expectedVersion,
            Boolean enabled,
            Long feeRatePpm,
            Long delayMs,
            Integer workBatchSize,
            Integer maxPagesPerRun,
            Integer maxWorkBytes,
            Boolean bookAuctionEnabled,
            Long bookAuctionPriceBandBps,
            Long takeoverAccountUserId,
            String reason) {
        var all = settings.current().settings();
        var old = all.liquidation();
        var next =
                new LifecycleBusinessSettings.Liquidation(
                        LifecycleSettingsSnapshot.coalesce(enabled, old.enabled()),
                        LifecycleSettingsSnapshot.coalesce(feeRatePpm, old.feeRatePpm()),
                        LifecycleSettingsSnapshot.coalesce(delayMs, old.delayMs()),
                        LifecycleSettingsSnapshot.coalesce(workBatchSize, old.workBatchSize()),
                        LifecycleSettingsSnapshot.coalesce(maxPagesPerRun, old.maxPagesPerRun()),
                        LifecycleSettingsSnapshot.coalesce(maxWorkBytes, old.maxWorkBytes()),
                        LifecycleSettingsSnapshot.coalesce(
                                bookAuctionEnabled, old.bookAuctionEnabled()),
                        LifecycleSettingsSnapshot.coalesce(
                                bookAuctionPriceBandBps, old.bookAuctionPriceBandBps()),
                        LifecycleSettingsSnapshot.coalesce(
                                takeoverAccountUserId, old.takeoverAccountUserId()));
        settings.save(
                new LifecycleBusinessSettings(all.funding(), next, all.insurance(), all.adl()),
                expectedVersion,
                admin,
                reason);
        return current();
    }
}
