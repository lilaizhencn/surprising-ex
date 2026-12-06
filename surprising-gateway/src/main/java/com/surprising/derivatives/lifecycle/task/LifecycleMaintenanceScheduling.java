package com.surprising.derivatives.lifecycle.task;

import com.surprising.derivatives.lifecycle.model.LifecycleSettingsSnapshot;
import com.surprising.derivatives.lifecycle.service.LifecycleBusinessSettingsService;
import com.surprising.funding.provider.config.FundingProperties;
import com.surprising.funding.provider.task.FundingMaintenanceTask;
import com.surprising.gateway.provider.support.DynamicIntervalScheduling;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

/** Owns lifecycle deadlines; funding keeps its separate scheduler and perpetual-only activation. */
@Component
public final class LifecycleMaintenanceScheduling extends DynamicIntervalScheduling {
    public LifecycleMaintenanceScheduling(
            @Qualifier("taskScheduler") TaskScheduler scheduler,
            DerivativesLifecycleMaintenanceTask tasks,
            LifecycleBusinessSettingsService settings,
            ObjectProvider<FundingMaintenanceTask> fundingTasks,
            ObjectProvider<FundingProperties> fundingProperties,
            @Qualifier("fundingScheduler") ObjectProvider<TaskScheduler> fundingScheduler) {
        addJob(
                scheduler,
                tasks::processLiquidationWork,
                () -> settings.current().settings().liquidation().delayMs());
        addJob(
                scheduler,
                tasks::coverInsuranceDeficits,
                () -> settings.current().settings().insurance().scanDelayMs());
        addJob(
                scheduler,
                tasks::processAdlDeficits,
                () -> settings.current().settings().adl().scanDelayMs());
        var funding = fundingTasks.getIfAvailable();
        if (funding != null) {
            var properties = fundingProperties.getObject();
            var separateScheduler = fundingScheduler.getObject();
            addJob(
                    separateScheduler,
                    funding::publishRates,
                    () -> properties.getCalculation().getPublishDelayMs());
            addJob(
                    separateScheduler,
                    funding::settleDueRates,
                    () -> properties.getSettlement().getSettleDelayMs());
        }
    }

    @EventListener
    public void settingsInstalled(LifecycleSettingsSnapshot settings) {
        refreshJobs();
    }
}
