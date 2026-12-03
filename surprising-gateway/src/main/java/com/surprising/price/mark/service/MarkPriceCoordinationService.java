package com.surprising.price.mark.service;

import com.surprising.price.common.PriceLeaseRepository;
import com.surprising.price.common.PriceSequenceRepository;
import com.surprising.price.mark.model.MarkPriceModels.MarkPriceEncoding;
import java.time.Duration;
import org.springframework.stereotype.Service;

/**
 * 聚合标记价发布所需的序列、租约和编码能力。
 *
 * <p>底层 Repository 均保持单表职责，跨存储能力由本服务统一编排。
 */
@Service
public class MarkPriceCoordinationService {

    private final PriceLeaseRepository leaseRepository;
    private final PriceSequenceRepository sequenceRepository;
    private final MarkPriceEncodingService encodingService;

    public MarkPriceCoordinationService(PriceLeaseRepository leaseRepository,
                                        PriceSequenceRepository sequenceRepository,
                                        MarkPriceEncodingService encodingService) {
        this.leaseRepository = leaseRepository;
        this.sequenceRepository = sequenceRepository;
        this.encodingService = encodingService;
    }

    public long nextSequence(String module, String instrumentId) {
        return sequenceRepository.next(module, instrumentId);
    }

    public boolean acquireLease(String module, String instrumentId, String ownerId, Duration leaseDuration) {
        return leaseRepository.acquire(module, instrumentId, ownerId, leaseDuration);
    }

    public MarkPriceEncoding currentEncoding(String instrumentId) {
        return encodingService.currentEncoding(instrumentId);
    }
}
