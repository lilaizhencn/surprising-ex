package com.surprising.trading.order.service;

import com.surprising.product.api.*;
import com.surprising.trading.api.cache.FeeScheduleSnapshotCache;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.order.model.OrderDomainModels.*;
import com.surprising.trading.order.repository.OrderFeeRepository;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class TradingFeeService {
    private final OrderFeeRepository orderFeeRepository;
    private final InstrumentSnapshotRuleLookup instrumentRuleLookup;
    private final OrderFeeSnapshotLookup feeSnapshotLookup;
    private final FeeScheduleEventPublisher eventPublisher;
    private final FeeScheduleSnapshotCache feeScheduleSnapshotCache;
    private final TradingOrderProperties properties;
    private final FeePolicyCoreImporter coreImporter;

    @org.springframework.beans.factory.annotation.Autowired
    public TradingFeeService(
            OrderFeeRepository orderFeeRepository,
            InstrumentSnapshotRuleLookup instrumentRuleLookup,
            OrderFeeSnapshotLookup feeSnapshotLookup,
            FeeScheduleEventPublisher eventPublisher,
            FeeScheduleSnapshotCache feeScheduleSnapshotCache,
            TradingOrderProperties properties,
            FeePolicyCoreImporter coreImporter) {
        this.orderFeeRepository = orderFeeRepository;
        this.instrumentRuleLookup = instrumentRuleLookup;
        this.feeSnapshotLookup = feeSnapshotLookup;
        this.eventPublisher = eventPublisher;
        this.feeScheduleSnapshotCache = feeScheduleSnapshotCache;
        this.properties = properties;
        this.coreImporter = coreImporter;
    }

    public EffectiveTradingFeeResponse effectiveFee(
            long userId, String instrumentId, long instrumentChangeId) {
        return effectiveFee(userId, instrumentId, instrumentChangeId, null);
    }

    public EffectiveTradingFeeResponse effectiveFee(
            long userId, String instrumentId, long instrumentChangeId, ProductLine productLine) {
        Guards.rejectIf(userId <= 0, "userId must be positive");
        String normalizedSymbol = instrumentId;
        long resolvedVersion =
                instrumentChangeId > 0 ? instrumentChangeId : currentVersion(normalizedSymbol);
        Instant now = Instant.now();
        OrderFeeSnapshot snapshot =
                (feeSnapshotLookup == null
                                ? java.util.Optional.<OrderFeeSnapshot>empty()
                                : feeSnapshotLookup.lookup(
                                        productLine,
                                        userId,
                                        normalizedSymbol,
                                        resolvedVersion,
                                        now))
                        .orElseThrow(() -> new IllegalStateException("fee schedule unavailable"));
        Guards.rejectStateIf(
                productLine != null && snapshot.productLine() != productLine,
                () -> "fee schedule unavailable for productLine: " + productLine);
        return new EffectiveTradingFeeResponse(
                userId,
                snapshot.productLine(),
                normalizedSymbol,
                resolvedVersion,
                snapshot.makerFeeRatePpm(),
                snapshot.takerFeeRatePpm(),
                snapshot.source(),
                now);
    }

    public FeeScheduleResponse upsertSchedule(FeeScheduleUpsertRequest request) {
        validateSchedulePolicy(request);
        requireCurrentProductLine(request.productLine());
        long feeScheduleId = request.feeScheduleId();
        Guards.rejectIf(feeScheduleId <= 0, "feeScheduleId must be positive");
        Instant now = Instant.now();
        FeeScheduleResponse previous =
                feeScheduleSnapshotCache == null
                        ? null
                        : feeScheduleSnapshotCache
                                .find(request.productLine(), feeScheduleId)
                                .orElse(null);
        FeeScheduleResponse response =
                new FeeScheduleResponse(
                        feeScheduleId,
                        request.productLine(),
                        request.userId(),
                        request.instrumentId(),
                        request.makerFeeRatePpm(),
                        request.takerFeeRatePpm(),
                        request.sourceType() == null
                                ? com.surprising.trading.api.model.TradingApiModels
                                        .FeeScheduleSourceType.USER_OVERRIDE
                                : request.sourceType(),
                        request.tierCode(),
                        request.reason(),
                        request.status() == null ? FeeScheduleStatus.ACTIVE : request.status(),
                        request.effectiveTime() == null ? now : request.effectiveTime(),
                        request.expireTime(),
                        previous == null || previous.createdAt() == null
                                ? now
                                : previous.createdAt(),
                        now);
        Guards.rejectStateIf(eventPublisher == null, "费率事件发布器未配置");
        eventPublisher.publish(response);
        coreImporter.importPolicy(response);
        return response;
    }

    public FeeScheduleResponse disableSchedule(long feeScheduleId) {
        return disableSchedule(feeScheduleId, currentProductLine());
    }

    public FeeScheduleResponse disableSchedule(long feeScheduleId, ProductLine productLine) {
        Guards.rejectIf(feeScheduleId <= 0, "feeScheduleId must be positive");
        requireCurrentProductLine(productLine);
        FeeScheduleResponse current =
                feeScheduleSnapshotCache == null
                        ? null
                        : feeScheduleSnapshotCache.find(productLine, feeScheduleId).orElse(null);
        Guards.rejectStateIf(
                current == null, () -> "fee schedule not found in JVM snapshot: " + feeScheduleId);
        if (current.status() == FeeScheduleStatus.DISABLED) {
            return current;
        }
        FeeScheduleResponse response =
                new FeeScheduleResponse(
                        current.feeScheduleId(),
                        current.productLine(),
                        current.userId(),
                        current.instrumentId(),
                        current.makerFeeRatePpm(),
                        current.takerFeeRatePpm(),
                        current.sourceType(),
                        current.tierCode(),
                        current.reason(),
                        FeeScheduleStatus.DISABLED,
                        current.effectiveTime(),
                        current.expireTime(),
                        current.createdAt(),
                        Instant.now());
        Guards.rejectStateIf(eventPublisher == null, "费率事件发布器未配置");
        eventPublisher.publish(response);
        coreImporter.importPolicy(response);
        return response;
    }

    /** 唯一内部 RPC 的启动快照查询；其他模块不直接读取费率表。 */
    public FeeScheduleSnapshotResponse snapshot(ProductLine productLine) {
        Guards.requireNonNull(productLine, "productLine is required");
        requireCurrentProductLine(productLine);
        Guards.rejectStateIf(
                feeScheduleSnapshotCache == null
                        || !feeScheduleSnapshotCache.initialized(productLine),
                () -> "费率 JVM 快照尚未初始化: " + productLine);
        List<FeeScheduleResponse> schedules = feeScheduleSnapshotCache.schedules(productLine);
        long sequence =
                schedules.stream().mapToLong(FeeScheduleResponse::feeScheduleId).max().orElse(0L);
        return new FeeScheduleSnapshotResponse(
                productLine, sequence, Integer.toHexString(schedules.hashCode()), schedules);
    }

    public FeeScheduleQueryResponse querySchedules(
            ProductLine productLine,
            long userId,
            String instrumentId,
            FeeScheduleStatus status,
            FeeSchedulePageQuery query) {
        requireCurrentProductLine(productLine);
        return orderFeeRepository.querySchedulesPage(
                productLine, userId, instrumentId, status, query);
    }

    private void validateSchedulePolicy(FeeScheduleUpsertRequest request) {
        Guards.rejectIf(
                request.makerFeeRatePpm() > request.takerFeeRatePpm(),
                "makerFeeRatePpm cannot exceed takerFeeRatePpm");
        Instant effectiveTime = request.effectiveTime();
        Instant expireTime = request.expireTime();
        Guards.rejectIf(
                effectiveTime != null && expireTime != null && !expireTime.isAfter(effectiveTime),
                "expireTime must be after effectiveTime");
    }

    private long currentVersion(String instrumentId) {
        InstrumentRule rule =
                instrumentRuleLookup
                        .currentRule(instrumentId)
                        .orElseThrow(() ->
                                new IllegalStateException("instrument not found: " + instrumentId));
        return rule.changeId();
    }

    private void requireCurrentProductLine(ProductLine requested) {
        Guards.rejectStateIf(properties == null || properties.getKafka() == null, "交易费率服务未配置产品线");
        ProductLineConfiguration.requireSame(properties.getProductLine(), requested, "trading fee");
    }

    private ProductLine currentProductLine() {
        Guards.rejectStateIf(
                properties == null
                        || properties.getKafka() == null
                        || properties.getProductLine() == null,
                "交易费率服务未配置产品线");
        return properties.getProductLine();
    }
}
