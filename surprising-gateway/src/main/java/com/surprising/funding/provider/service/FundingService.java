package com.surprising.funding.provider.service;

import com.surprising.aeron.client.AeronLifecycleRetry;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.funding.api.model.FundingApiModels.*;
import com.surprising.funding.provider.config.FundingProperties;
import com.surprising.funding.provider.model.*;
import com.surprising.funding.provider.model.FundingProviderModels.*;
import com.surprising.funding.provider.repository.*;
import com.surprising.price.api.model.PriceApiModels.PerpFundingRateEvent;
import com.surprising.price.consumer.LatestMarkPriceCache;
import com.surprising.price.mark.service.MarkPriceService;
import com.surprising.realtime.api.RealtimeJsonPublisher;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class FundingService {
    private final FundingProperties properties;
    private final FundingLeaseRepository leaseRepository;
    private final FundingSequenceRepository sequenceRepository;
    private final FundingRateInputRepository rateInputRepository;
    private final FundingRateRepository rateRepository;
    private final FundingSettlementRateRepository settlementRepository;
    private final FundingPaymentRepository paymentRepository;
    private final FundingSettlementProjectionRepository settlementProjection;
    private final LatestMarkPriceCache markPriceCache;
    private final LatestFundingRateCache latestFundingRateCache;
    private final FundingAeronGateway aeron;
    private final RealtimeJsonPublisher realtime;
    private final MarkPriceService markPriceService;
    private final String nodeId;
    private final AeronLifecycleRetry lifecycleRetry = new AeronLifecycleRetry();

    public FundingService(
            FundingProperties properties,
            FundingLeaseRepository leaseRepository,
            FundingSequenceRepository sequenceRepository,
            FundingRateInputRepository rateInputRepository,
            FundingRateRepository rateRepository,
            FundingSettlementRateRepository settlementRepository,
            FundingPaymentRepository paymentRepository,
            LatestFundingRateCache latestFundingRateCache,
            FundingAeronGateway aeron,
            FundingSettlementProjectionRepository settlementProjection,
            LatestMarkPriceCache markPriceCache,
            @Autowired(required = false) RealtimeJsonPublisher realtime,
            @Autowired(required = false) MarkPriceService markPriceService) {
        this.settlementProjection = settlementProjection;
        this.markPriceCache = markPriceCache;
        this.properties = properties;
        this.leaseRepository = leaseRepository;
        this.sequenceRepository = sequenceRepository;
        this.rateInputRepository = rateInputRepository;
        this.rateRepository = rateRepository;
        this.settlementRepository = settlementRepository;
        this.paymentRepository = paymentRepository;
        this.latestFundingRateCache = latestFundingRateCache;
        this.aeron = aeron;
        this.realtime = realtime;
        this.markPriceService = markPriceService;
        Guards.rejectIf(
                !properties.isFundingProductLine(),
                "funding provider requires a funding ProductLine");
        this.nodeId = resolveNodeId(properties.getCoordination().getNodeId());
    }

    public void publishRates() {
        if (!properties.getCalculation().isEnabled()) return;
        Instant now = Instant.now();
        for (var input : rateInputRepository.find(properties.getCalculation().getMaxMarkAge())) {
            if (!ownsSymbol(input.instrumentId())) continue;
            long sequence = sequenceRepository.next(input.instrumentId());
            long rawRate = Math.addExact(input.interestRatePpm(), input.premiumRatePpm());
            long fundingRate =
                    FundingMath.clampRate(
                            rawRate, input.fundingRateFloorPpm(), input.fundingRateCapPpm());
            Instant fundingTime = FundingTime.nextFundingTime(now, input.fundingIntervalHours());
            FundingRateResponse rate =
                    new FundingRateResponse(
                            input.instrumentId(),
                            sequence,
                            fundingRate,
                            input.premiumRatePpm(),
                            input.interestRatePpm(),
                            fundingTime,
                            input.fundingIntervalHours(),
                            "PREDICTED",
                            now);
            latestFundingRateCache.update(rate);
            if (markPriceService != null) {
                markPriceService.acceptFundingRate(fundingRateEvent(rate));
            }
            if (realtime != null) {
                realtime.publish(
                        properties.getProductLine(),
                        RealtimeFrame.Kind.FUNDING,
                        rate.instrumentId(),
                        rate.instrumentId(),
                        rate.sequence(),
                        rate.eventTime(),
                        rate);
            }
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean settling =
            new java.util.concurrent.atomic.AtomicBoolean();

    public SettlementCycle settleDueRates() {
        if (!settling.compareAndSet(false, true)) return SettlementCycle.disabled();
        try {
            return lifecycleRetry.execute(this::settleDueRatesInternal);
        } finally {
            settling.set(false);
        }
    }

    private SettlementCycle settleDueRatesInternal() {
        if (!properties.getSettlement().isEnabled()) return SettlementCycle.disabled();
        Instant now = Instant.now();
        int dueRates = 0;
        int settledRates = 0;
        int pages = 0;
        int failedRates = 0;
        for (FundingRateResponse prediction :
                latestFundingRateCache.duePredictions(now).stream()
                        .limit(properties.getSettlement().getBatchSize())
                        .toList()) {
            FundingRateResponse rate = prediction;
            dueRates++;
            if (!ownsSymbol(rate.instrumentId())) continue;
            try {
                var gateResponse =
                        aeron.query(
                                CoreMessageType.INSTRUMENT_MAINTENANCE_QUERY,
                                UUID.randomUUID(),
                                com.surprising.aeron.protocol.CoreMaintenanceCodec.encodeQuery(
                                        new com.surprising.aeron.protocol.CoreMaintenanceCodec
                                                .Query(rate.instrumentId(), 0, 1)));
                Guards.rejectStateIf(
                        gateResponse == null
                                || gateResponse.status()
                                        != com.surprising.aeron.protocol.CoreProtocolModels
                                                .ResponseStatus.OK,
                        "Aeron maintenance state unavailable");
                var gate =
                        com.surprising.aeron.protocol.CoreMaintenanceCodec.decodePage(
                                        gateResponse.data())
                                .state();
                if (gate.mode()
                        == com.surprising.aeron.protocol.CoreProtocolModels
                                .CoreInstrumentMaintenance.Mode.CLOSED) {
                    latestFundingRateCache.removeIfCurrent(rate);
                    continue; // No funding payment occurred; do not publish a false FINAL rate.
                }
                if (gate.mode()
                        == com.surprising.aeron.protocol.CoreProtocolModels
                                .CoreInstrumentMaintenance.Mode.SETTLEMENT) continue;
                var probe = new CoreFundingSettlement(rate.fundingTime().toEpochMilli(), rate);
                CoreFundingProgressView persisted =
                        decodeProgressOrQuery(rate.instrumentId(), probe, null);
                if (persisted != null
                        && (persisted.settlementId() > probe.settlementId()
                                || persisted.complete()
                                        && persisted.settlementId() == probe.settlementId())) {
                    latestFundingRateCache.removeThrough(rate.instrumentId(), rate.fundingTime());
                    continue; // Only committed replay may publish FINAL history, never a replayed
                    // prediction.
                }
                CoreFundingSettlement settlement = reserveCore(rate);
                rate = settlement.rate();
                String commandPrefix =
                        properties.getProductLine()
                                + ":funding:"
                                + rate.instrumentId()
                                + ':'
                                + settlement.settlementId();
                long cursor = 0;
                if (persisted != null && !persisted.complete()) {
                    cursor = persisted.nextCursorUserId();
                }
                boolean complete = false;
                for (int page = 0; page < properties.getSettlement().getMaxPagesPerRun(); page++) {
                    UUID commandId =
                            UUID.nameUUIDFromBytes(
                                    (commandPrefix + ':' + cursor)
                                            .getBytes(StandardCharsets.UTF_8));
                    CoreResponse response =
                            aeron.commandWithResponse(
                                    CoreMessageType.APPLY_FUNDING,
                                    commandId,
                                    TradingCommandCodec.encodeApplyFunding(
                                            new ApplyFundingCommand(
                                                    settlement.settlementId(),
                                                    rate.instrumentId(),
                                                    rate.fundingRatePpm(),
                                                    cursor,
                                                    ApplyFundingCommand.DEFAULT_MAX_USERS)));
                    pages++;
                    CoreFundingProgressView progress =
                            decodeProgressOrQuery(rate.instrumentId(), settlement, response);
                    Guards.rejectStateIf(progress == null, "Aeron funding progress is required");
                    if (progress.complete()) {
                        complete = true;
                        break;
                    }
                    Guards.rejectStateIf(
                            progress.nextCursorUserId() <= cursor,
                            "Aeron funding cursor did not advance");
                    cursor = progress.nextCursorUserId();
                }
                if (!complete) continue;
                latestFundingRateCache.removeThrough(rate.instrumentId(), rate.fundingTime());
                settledRates++;
            } catch (Exception exception) {
                failedRates++;
                log.error(
                        "Aeron funding settlement failed instrumentId={} fundingTime={}: {}",
                        rate.instrumentId(),
                        rate.fundingTime(),
                        exception.getMessage(),
                        exception);
            }
        }
        return new SettlementCycle(true, dueRates, settledRates, pages, failedRates);
    }

    /** Freshness is a business precondition. Freeze before any mutating Core funding page. */
    private CoreFundingSettlement reserveCore(FundingRateResponse rate) {
        markPriceCache
                .fresh(rate.instrumentId(), properties.getCalculation().getMaxMarkAge())
                .orElseThrow(() ->
                        new IllegalStateException(
                                "fresh mark price not found for " + rate.instrumentId()));
        long settlementId = rate.fundingTime().toEpochMilli();
        Guards.rejectIf(settlementId <= 0, "funding time must produce a positive settlement id");
        return new CoreFundingSettlement(
                settlementId, settlementRepository.reserve(rate, settlementId));
    }

    private CoreFundingProgressView decodeProgressOrQuery(
            String instrumentId, CoreFundingSettlement settlement, CoreResponse response) {
        CoreResponse effective = response;
        if (effective == null || effective.data().length == 0) {
            try {
                effective =
                        aeron.query(
                                CoreMessageType.FUNDING_PROGRESS_QUERY,
                                UUID.randomUUID(),
                                com.surprising.aeron.protocol.CoreStateQueryCodec
                                        .encodeFundingProgressQuery(instrumentId));
            } catch (RuntimeException exception) {
                throw new IllegalStateException("Aeron funding progress unavailable", exception);
            }
        }
        if (effective == null
                || (effective.status()
                                != com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus
                                        .OK
                        && effective.commandStatus()
                                != com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus
                                        .APPLIED)
                || effective.data().length == 0) {
            throw new IllegalStateException("Aeron funding progress unavailable");
        }
        CoreFundingProgressView progress = CoreFundingProgressCodec.decode(effective.data());
        if (progress.settlementId() != 0 && progress.settlementId() != settlement.settlementId()) {
            // The progress query returns the most recent settlement for this instrument.
            // A finished earlier funding interval does not belong to the new interval.
            if (progress.settlementId() > settlement.settlementId()) return progress;
            if (progress.complete()) return null;
            throw new IllegalStateException("Aeron funding settlement progress mismatch");
        }
        return progress;
    }

    public FundingRateResponse latestRate(String instrumentId) {
        return latestFundingRateCache.requireFresh(normalizeSymbol(instrumentId));
    }

    public FundingRateQueryResponse rateHistory(String instrumentId, FundingPageQuery query) {
        var page = rateRepository.historyPage(instrumentId, query);
        return new FundingRateQueryResponse(
                page.items().size(),
                page.items(),
                page.nextCursor(),
                page.hasMore(),
                page.sort(),
                page.limit());
    }

    public FundingSettlementResponse latestSettlement(String instrumentId) {
        return settlementProjection
                .latestCore(normalizeSymbol(instrumentId))
                .orElseThrow(() ->
                        new java.util.NoSuchElementException(
                                "funding settlement not found for instrumentId: " + instrumentId));
    }

    public FundingPaymentQueryResponse payments(
            long userId, String instrumentId, FundingPageQuery query) {
        var page = paymentRepository.corePage(userId, instrumentId, query);
        return new FundingPaymentQueryResponse(
                page.items().size(),
                page.items(),
                page.nextCursor(),
                page.hasMore(),
                page.sort(),
                page.limit());
    }

    private boolean ownsSymbol(String instrumentId) {
        return !properties.getCoordination().isEnabled()
                || leaseRepository.acquire(
                        instrumentId, nodeId, properties.getCoordination().getLeaseDuration());
    }

    private PerpFundingRateEvent fundingRateEvent(FundingRateResponse rate) {
        return new PerpFundingRateEvent(
                rate.instrumentId(),
                new BigDecimal(FundingTime.rateDecimalString(rate.fundingRatePpm())),
                rate.fundingTime(),
                rate.fundingIntervalHours(),
                rate.sequence(),
                rate.eventTime());
    }

    private String normalizeSymbol(String instrumentId) {
        Guards.requireNonBlank(instrumentId, "instrumentId is required");
        String normalized = instrumentId.trim().toUpperCase(java.util.Locale.ROOT);
        Guards.rejectIf(
                !com.surprising.product.api.utils.InstrumentIds.valid(normalized),
                () -> "invalid instrumentId: " + instrumentId);
        return normalized;
    }

    public record SettlementCycle(
            boolean enabled, int dueRates, int settledRates, int pages, int failedRates) {
        static SettlementCycle disabled() {
            return new SettlementCycle(false, 0, 0, 0, 0);
        }
    }

    private String resolveNodeId(String configured) {
        return Guards.isBlank(configured) ? "funding-" + UUID.randomUUID() : configured.trim();
    }
}
