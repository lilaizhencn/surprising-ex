package com.surprising.price.index.task;

import com.surprising.price.index.client.ExternalSpotWebSocketManager;
import com.surprising.price.index.service.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

/** 指数价格模块定时任务入口，只负责调用服务层。 */
@Component
@DependsOn("priceBusinessSettingsService")
@RequiredArgsConstructor
public class IndexPriceMaintenanceTask {
    private final ExternalSpotWebSocketManager externalSpotWebSocketManager;
    private final ExchangeRateService exchangeRateService;
    private final IndexPriceService indexPriceService;

    public void refreshExternalConnections() {
        externalSpotWebSocketManager.refreshConnections();
    }

    public void refreshFiatRates() {
        exchangeRateService.refreshFiatRates();
    }

    public void refreshStableCoinRate() {
        exchangeRateService.refreshStableCoinRate();
    }

    public void calculateAndPublish() {
        indexPriceService.pollAndPublish();
    }
}
