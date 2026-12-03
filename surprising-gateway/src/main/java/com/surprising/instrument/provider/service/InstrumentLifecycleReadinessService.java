package com.surprising.instrument.provider.service;

import com.surprising.instrument.api.model.InstrumentApiModels.InstrumentLifecycleDrainEvent;
import com.surprising.instrument.provider.repository.InstrumentLifecycleDrainRepository;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InstrumentLifecycleReadinessService {

    private final InstrumentLifecycleDrainRepository drainRepository;

    public InstrumentLifecycleReadinessService(InstrumentLifecycleDrainRepository drainRepository) {
        this.drainRepository = drainRepository;
    }

    @EventListener
    @Transactional
    public void onDrainReady(InstrumentLifecycleDrainEvent event) {
        if (event != null) {
            acknowledge(event);
        }
    }

    @Transactional
    public void acknowledge(InstrumentLifecycleDrainEvent event) {
        drainRepository.acknowledge(event, Instant.now());
    }

    @Transactional(readOnly = true)
    public boolean isReady(ProductLine productLine, String symbol, long instrumentChangeId) {
        return drainRepository.isReady(productLine, symbol, instrumentChangeId);
    }
}
