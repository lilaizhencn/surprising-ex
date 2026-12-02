package com.surprising.price.mark.task;

import com.surprising.price.mark.service.MarkPriceService;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.DependsOn;

/**
 * 标记价格模块定时任务入口，只负责调用服务层。
 */
@Component
@DependsOn("priceBusinessSettingsService")
public class MarkPriceMaintenanceTask {

    private final MarkPriceService markPriceService;

    public MarkPriceMaintenanceTask(MarkPriceService markPriceService) {
        this.markPriceService = markPriceService;
    }

    public void publishMarkPrices() {
        markPriceService.publishMarkPrices();
    }
}
