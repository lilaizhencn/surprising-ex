package com.surprising.instrument.provider.service;

import com.surprising.instrument.api.model.InstrumentApiModels.InstrumentStatus;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.instrument.provider.config.InstrumentProperties;
import com.surprising.price.mark.service.MarkPriceService;
import com.surprising.price.mark.service.SettlementTwapCalculator;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class InstrumentLifecycleService {
    private final InstrumentStorageService storageService;
    private final InstrumentService instrumentService;
    private final InstrumentLifecycleReadinessService readinessService;
    private final InstrumentProperties properties;
    private final MarkPriceService markPriceService;

    public InstrumentLifecycleService(
            InstrumentStorageService storageService,
            InstrumentService instrumentService,
            InstrumentLifecycleReadinessService readinessService,
            InstrumentProperties properties) {
        this(storageService, instrumentService, readinessService, properties, null);
    }

    @Autowired
    public InstrumentLifecycleService(
            InstrumentStorageService storageService,
            InstrumentService instrumentService,
            InstrumentLifecycleReadinessService readinessService,
            InstrumentProperties properties,
            @Autowired(required = false) MarkPriceService markPriceService) {
        this.storageService = storageService;
        this.instrumentService = instrumentService;
        this.readinessService = readinessService;
        this.properties = properties;
        this.markPriceService = markPriceService;
    }

    public void advanceLifecycle() {
        if (!properties.getLifecycle().isEnabled()) {
            return;
        }
        Instant now = Instant.now();
        int batchSize = Math.max(1, properties.getLifecycle().getBatchSize());
        markExpiredContractsSettling(now, batchSize);
        closeSettledContracts(now, batchSize);
    }

    private void markExpiredContractsSettling(Instant now, int batchSize) {
        for (InstrumentResponse instrument : storageService.expiringContractsDue(now, batchSize)) {
            try {
                instrumentService.updateStatus(
                        instrument.instrumentId(),
                        instrument.contractType().productLine(),
                        InstrumentStatus.SETTLING);
            } catch (Exception ex) {
                log.error(
                        "Failed to mark expired instrument settling: symbol={} version={}",
                        instrument.symbol(),
                        instrument.changeId(),
                        ex);
            }
        }
    }

    private void closeSettledContracts(Instant now, int batchSize) {
        for (InstrumentResponse instrument : storageService.settlingContractsDue(now, batchSize)) {
            try {
                if (!readinessService.isReady(
                        instrument.contractType().productLine(),
                        Integer.toString(instrument.instrumentId()),
                        instrument.lastChangeId())) {
                    continue;
                }
                Instant expiry =
                        instrument.expiryTime() != null
                                ? instrument.expiryTime()
                                : instrument.deliveryTime();
                if (markPriceService != null && expiry != null && instrument.priceTickUnits() > 0) {
                    String priceSymbol =
                            instrument.contractType().isOption()
                                            && instrument.underlyingInstrumentId() != null
                                            && !instrument.underlyingInstrumentId().isBlank()
                                    ? instrument.underlyingInstrumentId()
                                    : Integer.toString(instrument.instrumentId());
                    long quoteScaleUnits =
                            BigDecimal.TEN.pow(Math.max(0, instrument.pricePrecision())).longValueExact();
                    var twapOpt =
                            markPriceService.settlementTwap(
                                    priceSymbol,
                                    expiry,
                                    quoteScaleUnits,
                                    instrument.priceTickUnits(),
                                    Math.max(0, instrument.pricePrecision()));
                    if (twapOpt.isPresent()) {
                        SettlementTwapCalculator.TwapSettlementPrice twap = twapOpt.get();
                        instrumentService.closeForSettlement(
                                instrument.instrumentId(),
                                instrument.contractType().productLine(),
                                twap.priceTicks(),
                                twap.priceUnits(),
                                "SYSTEM:TWAP_AUTO",
                                "Auto 30m TWAP settlement (samples=" + twap.sampleCount() + ")");
                        log.info(
                                "Auto-closed settling instrument using 30m TWAP: symbol={} ticks={}"
                                        + " units={} samples={}",
                                instrument.symbol(),
                                twap.priceTicks(),
                                twap.priceUnits(),
                                twap.sampleCount());
                        continue;
                    }
                }
                // 若 TWAP 样本不足或未启用自动采价，则保持 SETTLING 等待人工/内部确认入口固化结算价。
                log.info(
                        "Settling instrument is ready for settlement price confirmation: symbol={}"
                                + " version={}",
                        instrument.symbol(),
                        instrument.changeId());
            } catch (Exception ex) {
                log.error(
                        "Failed to close settled instrument: symbol={} version={}",
                        instrument.symbol(),
                        instrument.changeId(),
                        ex);
            }
        }
    }
}
