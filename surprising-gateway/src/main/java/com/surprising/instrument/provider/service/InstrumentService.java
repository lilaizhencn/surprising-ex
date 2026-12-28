package com.surprising.instrument.provider.service;

import static com.surprising.instrument.provider.exception.InstrumentOperationException.Reason.*;

import com.surprising.instrument.api.model.*;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.provider.config.InstrumentProperties;
import com.surprising.instrument.provider.exception.InstrumentOperationException;
import com.surprising.instrument.provider.model.InstrumentProviderModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;

@Service
public class InstrumentService {
    private final InstrumentStorageService storageService;
    private final InstrumentValidator instrumentValidator;
    private final InstrumentOutboxService outboxService;
    private final MarketSummaryService marketSummaries;
    private final ApplicationEventPublisher eventPublisher;
    private final java.util.function.LongSupplier nanoTime;
    private final Map<ProductLine, CatalogSnapshot> catalogSnapshots =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.locks.ReentrantLock snapshotLock =
            new java.util.concurrent.locks.ReentrantLock();
    private static final long CONFIG_RECHECK_NANOS =
            java.util.concurrent.TimeUnit.SECONDS.toNanos(5);

    private record CatalogSnapshot(
            String version, InstrumentSnapshotResponse response, long checkedAt) {}

    public InstrumentService(
            InstrumentStorageService storageService,
            InstrumentValidator instrumentValidator,
            InstrumentProperties properties,
            InstrumentOutboxService outboxService,
            MarketSummaryService marketSummaries) {
        this(storageService, instrumentValidator, properties, outboxService, marketSummaries, null);
    }

    @Autowired
    public InstrumentService(
            InstrumentStorageService storageService,
            InstrumentValidator instrumentValidator,
            InstrumentProperties properties,
            InstrumentOutboxService outboxService,
            MarketSummaryService marketSummaries,
            ApplicationEventPublisher eventPublisher) {
        this(
                storageService,
                instrumentValidator,
                properties,
                outboxService,
                marketSummaries,
                eventPublisher,
                System::nanoTime);
    }

    InstrumentService(
            InstrumentStorageService storageService,
            InstrumentValidator instrumentValidator,
            InstrumentProperties properties,
            InstrumentOutboxService outboxService,
            MarketSummaryService marketSummaries,
            ApplicationEventPublisher eventPublisher,
            java.util.function.LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.storageService = storageService;
        this.instrumentValidator = instrumentValidator;
        this.outboxService = outboxService;
        this.marketSummaries = marketSummaries;
        this.eventPublisher = eventPublisher;
    }

    @Transactional(readOnly = true)
    public InstrumentResponse defaultInstrument(ProductLine line) {
        return storageService
                .firstTrading(line)
                .orElseThrow(() ->
                        new InstrumentOperationException(
                                NOT_FOUND, "no trading instrument in product line: " + line));
    }

    public InstrumentResponse latest(int instrumentId, ProductLine productLine) {
        Guards.rejectIf(
                instrumentId <= 0 || productLine == null,
                "productLine and positive instrumentId are required");
        var value =
                storageService
                        .latest(instrumentId, productLine)
                        .orElseThrow(() ->
                                new InstrumentOperationException(
                                        NOT_FOUND,
                                        "instrument not found for productLine: "
                                                + productLine
                                                + ":"
                                                + instrumentId));
        Guards.rejectStateIf(
                value.contractType().productLine() != productLine
                        || value.instrumentId() != instrumentId,
                "instrument product current mismatch");
        return value;
    }

    public InstrumentResponse publicLatest(int instrumentId, ProductLine productLine) {
        var result = latest(instrumentId, productLine);
        if (!publiclyVisible(result)
                && !(result.contractType().productLine().isDeliveryProduct()
                        && result.status() == InstrumentStatus.CLOSED))
            throw new InstrumentOperationException(NOT_FOUND, "instrument is not listed");
        return result;
    }

    public InstrumentCatalog publicCatalog(
            ProductLine line,
            InstrumentType type,
            InstrumentStatus status,
            boolean includeSummary) {
        var allVisible =
                (line == null
                                ? java.util.Arrays.stream(ProductLine.values())
                                        .flatMap(
                                                product -> snapshot(product).instruments().stream())
                                : snapshot(line).instruments().stream())
                        .filter(InstrumentService::publiclyVisible)
                        .toList();
        var visible =
                allVisible.stream()
                        .filter(row -> type == null || row.instrumentType() == type)
                        .filter(row -> status == null || row.status() == status)
                        .sorted(Comparator.comparing(InstrumentResponse::symbol))
                        .toList();
        var response = new InstrumentQueryResponse(visible.size(), visible);
        var summaries =
                includeSummary
                        ? marketSummaries.summaries(
                                line,
                                allVisible.stream()
                                        .map(InstrumentResponse::instrumentId)
                                        .distinct()
                                        .sorted()
                                        .toList(),
                                Instant.now())
                        : java.util.Map
                                .<Integer,
                                        com.surprising.instrument.provider.model.MarketSummaryRows
                                                .Summary>
                                        of();
        return new InstrumentCatalog(response, summaries);
    }

    public com.surprising.instrument.provider.model.MarketSummaryRows.DaySummary daySummary(
            ProductLine line, int instrumentId) {
        return marketSummaries.daySummary(line, instrumentId, Instant.now());
    }

    // 结算中的交割合约可供持仓和减仓定位；开仓权限仍由交易校验控制。
    private static boolean publiclyVisible(InstrumentResponse instrument) {
        return instrument.status().visible()
                || (instrument.contractType().productLine().isDeliveryProduct()
                        && instrument.status() == InstrumentStatus.SETTLING);
    }

    public com.surprising.instrument.api.model.InstrumentApiModels.InstrumentTradeEncoding
            tradeEncoding(ProductLine line, int instrumentId, long id) {
        return storageService.tradeEncoding(line, instrumentId, id);
    }

    public InstrumentQueryResponse list(InstrumentType type, InstrumentStatus status) {
        var rows = storageService.list(type, status);
        return new InstrumentQueryResponse(rows.size(), rows);
    }

    public Map<String, Long> assetScales() {
        long now = nanoTime.getAsLong();
        for (CatalogSnapshot snapshot : catalogSnapshots.values()) {
            if (now - snapshot.checkedAt() < CONFIG_RECHECK_NANOS)
                return snapshot.response().assetScales();
        }
        return snapshot(ProductLine.SPOT).assetScales();
    }

    public InstrumentQueryResponse list(
            ProductLine productLine, InstrumentType type, InstrumentStatus status) {
        var rows = storageService.list(productLine, type, status);
        return new InstrumentQueryResponse(rows.size(), rows);
    }

    /** 返回指定产品线的完整合约快照，供其他服务启动初始化和缓存修复使用。 */
    public InstrumentSnapshotResponse snapshot(ProductLine productLine) {
        Guards.requireNonNull(productLine, "productLine is required");
        long now = nanoTime.getAsLong();
        CatalogSnapshot cached = catalogSnapshots.get(productLine);
        if (cached != null && now - cached.checkedAt() < CONFIG_RECHECK_NANOS)
            return cached.response();
        snapshotLock.lock();
        try {
            now = nanoTime.getAsLong();
            CatalogSnapshot previous = catalogSnapshots.get(productLine);
            if (previous != null && now - previous.checkedAt() < CONFIG_RECHECK_NANOS)
                return previous.response();
            var configuration =
                    storageService.configuration(
                            productLine, previous == null ? null : previous.version());
            if (configuration == null) {
                Guards.rejectStateIf(previous == null, "合约快照尚未就绪");
                catalogSnapshots.put(
                        productLine,
                        new CatalogSnapshot(previous.version(), previous.response(), now));
                return previous.response();
            }
            var rows =
                    configuration.instruments().stream()
                            .map(InstrumentResponse::immutableCopy)
                            .toList();
            var scales = Map.copyOf(configuration.assetScales());
            long sequence =
                    rows.stream().mapToLong(InstrumentResponse::lastChangeId).max().orElse(0L);
            var response = new InstrumentSnapshotResponse(productLine, sequence, rows, scales);
            catalogSnapshots.put(
                    productLine, new CatalogSnapshot(configuration.version(), response, now));
            return response;
        } finally {
            snapshotLock.unlock();
        }
    }

    /** 本节点配置事务提交后失效；其他节点每五秒核对持久版本。 */
    @org.springframework.context.event.EventListener
    public void onInstrumentEvent(InstrumentEvent event) {
        if (event != null) catalogSnapshots.remove(event.productLine());
    }

    public InstrumentQueryResponse list(
            InstrumentType type, InstrumentStatus status, InstrumentPageQuery query) {
        var page = storageService.listPage(type, status, query);
        return new InstrumentQueryResponse(
                page.instruments().size(),
                page.instruments(),
                page.nextCursor(),
                page.hasMore(),
                page.sort(),
                page.limit());
    }

    public InstrumentQueryResponse list(
            ProductLine productLine,
            InstrumentType type,
            InstrumentStatus status,
            InstrumentPageQuery query) {
        var page = storageService.listPage(productLine, type, status, query);
        return new InstrumentQueryResponse(
                page.instruments().size(),
                page.instruments(),
                page.nextCursor(),
                page.hasMore(),
                page.sort(),
                page.limit());
    }

    public java.util.List<
                    com.surprising.instrument.api.model.InstrumentApiModels.InstrumentChangeEntry>
            changes(int instrumentId, ProductLine line, long beforeId, int limit) {
        return storageService.changes(line, instrumentId, beforeId, limit);
    }

    @Transactional
    public InstrumentResponse upsert(InstrumentUpsertRequest request) {
        // 内部配置安装入口不经过HTTP；先验证配置表示，再由业务规则校验金融/产品约束。
        com.surprising.instrument.provider.utils.InstrumentConfigurationFormats.validate(request);
        return upsert(request, InstrumentEventType.UPSERTED);
    }

    @Transactional
    public InstrumentResponse upsert(
            InstrumentUpsertRequest request, String operator, String reason) {
        return upsert(request, InstrumentEventType.UPSERTED, operator, reason);
    }

    /** Admin edits hold the row lock until the new configuration and audit are committed. */
    @Transactional
    public InstrumentResponse edit(
            InstrumentUpsertRequest request,
            String operator,
            String reason,
            long expectedChangeId) {
        instrumentValidator.validate(request);
        requireEditVersion(
                request.instrumentId(), request.contractType().productLine(), expectedChangeId);
        return upsert(request, InstrumentEventType.UPSERTED, operator, reason);
    }

    @Transactional
    public InstrumentResponse editStatus(
            int instrumentId,
            ProductLine line,
            InstrumentStatus status,
            String operator,
            String reason,
            long expectedChangeId) {
        requireEditVersion(instrumentId, line, expectedChangeId);
        return updateStatus(instrumentId, line, status, operator, reason);
    }

    private void requireEditVersion(Integer instrumentId, ProductLine line, long expectedChangeId) {
        if (instrumentId == null) {
            Guards.rejectIf(expectedChangeId != 0, "new instrument requires expectedChangeId 0");
            return;
        }
        storageService.lockForUpdate(instrumentId, line);
        if (expectedChangeId <= 0 || latest(instrumentId, line).lastChangeId() != expectedChangeId)
            throw new InstrumentOperationException(CONFLICT, "合约配置已更新，请重新加载后检查修改；本次修改未保存");
    }

    private InstrumentResponse upsert(
            InstrumentUpsertRequest request, InstrumentEventType eventType) {
        return upsert(request, eventType, "SYSTEM:INSTRUMENT", eventType.name());
    }

    private InstrumentResponse upsert(
            InstrumentUpsertRequest request,
            InstrumentEventType eventType,
            String operator,
            String reason) {
        instrumentValidator.validate(request);
        InstrumentResponse response =
                storageService.save(
                        normalizeSymbol(request.symbol()),
                        request,
                        operator,
                        reason,
                        Instant.now());
        publish(response, eventType);
        return response;
    }

    @Transactional
    public InstrumentResponse updateStatus(
            int instrumentId, ProductLine productLine, InstrumentStatus status) {
        return updateStatus(
                instrumentId, productLine, status, "SYSTEM:LIFECYCLE", "Lifecycle state update");
    }

    @Transactional
    public InstrumentResponse updateStatus(
            int instrumentId,
            ProductLine productLine,
            InstrumentStatus status,
            String operator,
            String reason) {
        InstrumentResponse current = latest(instrumentId, productLine);
        storageService.lockForUpdate(current.instrumentId(), current.contractType().productLine());
        current = latest(instrumentId, productLine);
        InstrumentUpsertRequest request =
                new InstrumentUpsertRequest(
                        current.instrumentId(),
                        current.symbol(),
                        current.instrumentType(),
                        current.contractType(),
                        current.baseAssetId(),
                        current.quoteAssetId(),
                        current.settleAssetId(),
                        current.contractMultiplierPpm(),
                        current.contractValueAssetId(),
                        current.priceTickUnits(),
                        current.quantityStepUnits(),
                        current.minQuantitySteps(),
                        current.maxQuantitySteps(),
                        current.minNotionalUnits(),
                        current.maxNotionalUnits(),
                        current.notionalMultiplierUnits(),
                        current.pricePrecision(),
                        current.quantityPrecision(),
                        current.supportedOrderTypes(),
                        current.supportedTimeInForce(),
                        current.postOnlyEnabled(),
                        current.reduceOnlyEnabled(),
                        current.marketOrderEnabled(),
                        current.maxLeveragePpm(),
                        current.initialMarginRatePpm(),
                        current.maintenanceMarginRatePpm(),
                        current.makerFeeRatePpm(),
                        current.takerFeeRatePpm(),
                        current.maxPositionNotionalUnits(),
                        current.userOpenInterestLimitRatePpm(),
                        current.userOpenInterestLimitFloorUnits(),
                        current.fundingIntervalHours(),
                        current.interestRatePpm(),
                        current.fundingRateCapPpm(),
                        current.fundingRateFloorPpm(),
                        current.impactNotionalUnits(),
                        current.minValidIndexSources(),
                        current.expiryTime(),
                        current.deliveryTime(),
                        current.underlyingInstrumentId(),
                        current.underlyingProductLine(),
                        current.strikePriceUnits(),
                        current.optionType(),
                        current.optionExerciseStyle(),
                        current.settlementMethod(),
                        status,
                        Instant.now(),
                        current.riskLimitBrackets(),
                        current.indexSources());
        // 这里校验的是数据库重建出的完整配置，防止状态变更传播损坏的持久化配置。
        com.surprising.instrument.provider.utils.InstrumentConfigurationFormats.validate(request);
        return upsert(request, InstrumentEventType.STATUS_CHANGED, operator, reason);
    }

    private void publish(InstrumentResponse response, InstrumentEventType eventType) {
        Instant eventTime = Instant.now();
        InstrumentEvent event =
                new InstrumentEvent(
                        response.instrumentId(),
                        response.symbol(),
                        response.lastChangeId(),
                        response.status(),
                        eventType,
                        eventTime,
                        response,
                        response.contractType().productLine(),
                        response.lastChangeId(),
                        storageService.assetScales());
        if (eventPublisher != null) {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                eventPublisher.publishEvent(event);
                            }
                        });
            } else {
                eventPublisher.publishEvent(event);
            }
        }
    }

    @Transactional
    public void publishProductLifecycleEvent(InstrumentResponse response) {
        throw new IllegalStateException("生命周期事件必须由结算价确认入口发布");
    }

    /** 只有带不可变结算价的入口才能发布到期结算事件。 */
    @Transactional
    public void publishProductLifecycleEvent(
            InstrumentResponse response,
            long settlementPriceTicks,
            long underlyingSettlementPriceUnits) {
        Instant eventTime = Instant.now();
        if (response.instrumentType() == InstrumentType.DELIVERY) {
            outboxService.enqueue(
                    "INSTRUMENT",
                    response.lastChangeId(),
                    response.contractType().productLine().name(),
                    Integer.toString(response.instrumentId()),
                    "DELIVERY_SETTLEMENT",
                    new DeliverySettlementEvent(
                            Integer.toString(response.instrumentId()),
                            response.changeId(),
                            response.contractType(),
                            settlementPriceTicks,
                            response.expiryTime(),
                            response.deliveryTime(),
                            response.settlementMethod(),
                            response.status(),
                            eventTime,
                            response),
                    eventTime);
            return;
        }
        if (response.instrumentType() == InstrumentType.OPTION) {
            outboxService.enqueue(
                    "INSTRUMENT",
                    response.lastChangeId(),
                    response.contractType().productLine().name(),
                    Integer.toString(response.instrumentId()),
                    "OPTION_EXERCISE",
                    new OptionExerciseEvent(
                            Integer.toString(response.instrumentId()),
                            response.changeId(),
                            response.underlyingInstrumentId(),
                            response.underlyingProductLine(),
                            response.strikePriceUnits(),
                            underlyingSettlementPriceUnits,
                            optionCashSettlementUnitsPerContract(
                                    response, underlyingSettlementPriceUnits),
                            response.optionType(),
                            response.optionExerciseStyle(),
                            response.expiryTime(),
                            response.deliveryTime(),
                            response.settlementMethod(),
                            response.status(),
                            eventTime,
                            response),
                    eventTime);
        }
    }

    /** 关闭到期品种时，把状态变更和产品结算事件写入同一个数据库事务。 */
    @Transactional
    public InstrumentResponse closeForSettlement(int instrumentId) {
        throw new IllegalStateException("关闭到期合约前必须确认结算价");
    }

    @Transactional
    public InstrumentResponse closeForSettlement(
            int instrumentId,
            ProductLine productLine,
            long settlementPriceTicks,
            long underlyingSettlementPriceUnits) {
        return closeForSettlement(
                instrumentId,
                productLine,
                settlementPriceTicks,
                underlyingSettlementPriceUnits,
                "SYSTEM:LIFECYCLE",
                "Confirm settlement");
    }

    @Transactional
    public InstrumentResponse closeForSettlement(
            int instrumentId,
            ProductLine productLine,
            long settlementPriceTicks,
            long underlyingSettlementPriceUnits,
            String operator,
            String reason) {
        Guards.rejectIf(
                productLine == null
                        || (!productLine.isDeliveryProduct() && productLine != ProductLine.OPTION),
                "交割或行权必须指定到期产品线");
        InstrumentResponse current = latest(instrumentId, productLine);
        storageService.lockForUpdate(current.instrumentId(), current.contractType().productLine());
        current = latest(instrumentId, productLine);
        // 已关闭合约的重复请求必须幂等返回，不能再次创建版本或重复发布资金事件。
        if (current.status() == InstrumentStatus.CLOSED) {
            return current;
        }
        if (current.status() != InstrumentStatus.SETTLING) {
            throw new InstrumentOperationException(
                    CONFLICT, "合约必须先进入 SETTLING 才能确认结算: " + current.symbol());
        }
        InstrumentResponse closed =
                updateStatus(instrumentId, productLine, InstrumentStatus.CLOSED, operator, reason);
        publishProductLifecycleEvent(closed, settlementPriceTicks, underlyingSettlementPriceUnits);
        return closed;
    }

    /** 在 Instrument 唯一入口冻结每份期权的现金收益，避免账户模块按自身价格精度重复换算。 标的价格必须落在标的最小价格档位上；否则拒绝发布不可审计的舍入结果。 */
    private long optionCashSettlementUnitsPerContract(
            InstrumentResponse option, long underlyingSettlementPriceUnits) {
        Guards.rejectIf(
                underlyingSettlementPriceUnits <= 0L
                        || option.strikePriceUnits() == null
                        || Guards.isBlank(option.underlyingInstrumentId())
                        || option.optionType() == null,
                "期权行权缺少完整标的结算信息");
        InstrumentResponse underlying =
                latest(
                        com.surprising.product.api.utils.InstrumentIds.parse(
                                option.underlyingInstrumentId()),
                        option.underlyingProductLine());
        if (underlying.instrumentType() == InstrumentType.OPTION
                || underlying.priceTickUnits() <= 0L
                || underlying.settleAssetId() != option.settleAssetId()) {
            throw new InstrumentOperationException(
                    CONFLICT, "期权标的合约规格不可用于现金结算: " + option.underlyingInstrumentId());
        }
        BigInteger underlyingPrice = BigInteger.valueOf(underlyingSettlementPriceUnits);
        BigInteger strike = BigInteger.valueOf(option.strikePriceUnits());
        BigInteger intrinsic =
                option.optionType()
                                == com.surprising.instrument.api.model.InstrumentApiModels
                                        .OptionType.CALL
                        ? underlyingPrice.subtract(strike).max(BigInteger.ZERO)
                        : strike.subtract(underlyingPrice).max(BigInteger.ZERO);
        BigInteger tick = BigInteger.valueOf(option.priceTickUnits());
        Guards.rejectIf(
                strike.remainder(tick).signum() != 0, "期权行权价未落在期权价格档位");
        BigInteger[] quotientAndRemainder = intrinsic.divideAndRemainder(tick);
        Guards.rejectIf(quotientAndRemainder[1].signum() != 0, "标的结算价未落在期权价格档位");
        return quotientAndRemainder[0]
                .multiply(BigInteger.valueOf(option.notionalMultiplierUnits()))
                .longValueExact();
    }

    private String normalizeSymbol(String symbol) {
        return symbol.trim().toUpperCase(java.util.Locale.ROOT);
    }
}
