package com.surprising.instrument.provider.service;

import com.surprising.instrument.api.model.InstrumentApiModels.InstrumentStatus;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.instrument.provider.config.InstrumentProperties;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class InstrumentLifecycleService {
    private final InstrumentStorageService storageService;
    private final InstrumentService instrumentService;
    private final InstrumentLifecycleReadinessService readinessService;
    private final InstrumentProperties properties;

    public InstrumentLifecycleService(
            InstrumentStorageService storageService,
            InstrumentService instrumentService,
            InstrumentLifecycleReadinessService readinessService,
            InstrumentProperties properties) {
        this.storageService = storageService;
        this.instrumentService = instrumentService;
        this.readinessService = readinessService;
        this.properties = properties;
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
                // 结算价必须由唯一的人工/内部确认入口固化；定时任务只能推进到 SETTLING，
                // 不能自行猜测结算价后关闭合约或发布不可逆资金事件。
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
