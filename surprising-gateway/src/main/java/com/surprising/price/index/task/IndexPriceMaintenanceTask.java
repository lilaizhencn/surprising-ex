package com.surprising.price.index.task;

import com.surprising.price.index.client.ExternalSpotWebSocketManager;
import com.surprising.price.index.service.ExchangeRateService;
import com.surprising.price.index.service.IndexPriceService;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.DependsOn;

/**
 * 指数价格模块定时任务入口，只负责调用服务层。
 */
@Component
@DependsOn("priceBusinessSettingsService")
public class IndexPriceMaintenanceTask {

    private final ExternalSpotWebSocketManager externalSpotWebSocketManager;
    private final ExchangeRateService exchangeRateService;
    private final IndexPriceService indexPriceService;

    public IndexPriceMaintenanceTask(ExternalSpotWebSocketManager externalSpotWebSocketManager,
                                     ExchangeRateService exchangeRateService,
                                     IndexPriceService indexPriceService) {
        this.externalSpotWebSocketManager = externalSpotWebSocketManager;
        this.exchangeRateService = exchangeRateService;
        this.indexPriceService = indexPriceService;
    }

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
