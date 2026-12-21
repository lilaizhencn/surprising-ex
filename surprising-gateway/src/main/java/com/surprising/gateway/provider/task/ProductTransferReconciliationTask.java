package com.surprising.gateway.provider.task;

import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.service.ProductTransferService;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ProductTransferReconciliationTask {
    private final ProductTransferService coordinator;
    private final GatewayProperties properties;

    @Scheduled(fixedDelayString = "${surprising.gateway.product-transfer.reconciliation-delay:5s}")
    public void reconcileProductTransfers() {
        coordinator.reconcile(properties.getProductTransfer().getReconciliationBatchSize());
    }
}
