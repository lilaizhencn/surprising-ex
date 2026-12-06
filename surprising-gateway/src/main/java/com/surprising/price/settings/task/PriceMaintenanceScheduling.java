package com.surprising.price.settings.task;

import com.surprising.gateway.provider.support.DynamicIntervalScheduling;
import com.surprising.price.index.config.IndexPriceProperties;
import com.surprising.price.index.task.IndexPriceMaintenanceTask;
import com.surprising.price.mark.config.MarkPriceProperties;
import com.surprising.price.mark.task.MarkPriceMaintenanceTask;
import com.surprising.price.settings.model.PriceSettingsSnapshot;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

/** Schedules price maintenance at business deadlines on the existing price scheduler. */
@Component
public final class PriceMaintenanceScheduling extends DynamicIntervalScheduling {
    public PriceMaintenanceScheduling(
            @Qualifier("taskScheduler") TaskScheduler scheduler,
            IndexPriceMaintenanceTask indexTasks,
            MarkPriceMaintenanceTask markTasks,
            IndexPriceProperties index,
            MarkPriceProperties mark) {
        addJob(
                scheduler,
                indexTasks::refreshExternalConnections,
                () -> index.getWebSocket().getRefreshDelayMs());
        addJob(scheduler, indexTasks::refreshFiatRates, () -> index.getFiat().getRefreshDelayMs());
        addJob(
                scheduler,
                indexTasks::refreshStableCoinRate,
                () -> index.getFiat().getStableCoin().getRefreshDelayMs());
        addJob(
                scheduler,
                indexTasks::calculateAndPublish,
                () -> index.getCalculation().getPollDelayMs());
        addJob(
                scheduler,
                markTasks::publishMarkPrices,
                () -> mark.getCalculation().getPublishIntervalMs());
    }

    @EventListener
    public void settingsInstalled(PriceSettingsSnapshot snapshot) {
        refreshJobs();
    }
}
