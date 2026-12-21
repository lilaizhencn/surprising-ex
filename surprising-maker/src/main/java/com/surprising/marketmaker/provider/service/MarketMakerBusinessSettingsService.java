package com.surprising.marketmaker.provider.service;

import com.surprising.marketmaker.provider.config.*;
import com.surprising.marketmaker.provider.store.MarketMakerBusinessSettingsStore;
import com.surprising.trading.api.utils.Guards;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class MarketMakerBusinessSettingsService {
    private final MarketMakerProperties properties;
    private final MarketMakerBusinessSettingsStore store;

    public MarketMakerBusinessSettingsStore.Settings current() {
        return store.load(properties.getProductLine());
    }

    public MarketMakerBusinessSettingsStore.Settings save(
            MarketMakerBusinessSettings settings, long version, String admin, String reason) {
        var candidate = new MarketMakerProperties();
        candidate.setProductLine(properties.getProductLine());
        candidate.install(settings);
        candidate.validateBusinessSettings();
        Guards.rejectIf(
                settings.referenceMarket().getMaxQuantitySteps()
                                < settings.referenceMarket().getMinQuantitySteps()
                        || settings.trade().getMaxQuantitySteps()
                                < settings.trade().getMinQuantitySteps(),
                "maximum quantity must not be below minimum quantity");
        var saved = store.save(properties.getProductLine(), settings, version, admin, reason);
        properties.install(saved.settings());
        return saved;
    }
}
