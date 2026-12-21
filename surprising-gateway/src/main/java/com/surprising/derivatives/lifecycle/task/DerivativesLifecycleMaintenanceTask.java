package com.surprising.derivatives.lifecycle.task;

import com.surprising.adl.provider.service.AdlService;
import com.surprising.insurance.provider.service.InsuranceService;
import com.surprising.liquidation.provider.service.LiquidationService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Single scheduler boundary for the derivatives lifecycle domains. */
@Component
@RequiredArgsConstructor
public final class DerivativesLifecycleMaintenanceTask {
    private final LiquidationService liquidation;
    private final InsuranceService insurance;
    private final AdlService adl;

    public void processLiquidationWork() {
        liquidation.processWork();
    }

    public void coverInsuranceDeficits() {
        insurance.coverDeficits();
    }

    public void processAdlDeficits() {
        adl.processResidualDeficits();
    }
}
