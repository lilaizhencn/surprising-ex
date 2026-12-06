package com.surprising.marketmaker.provider.store;

import com.surprising.marketmaker.provider.model.MakerModels.StrategyConfigOverride;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.Optional;

public interface MarketMakerStrategyOverrideStore {
    List<com.surprising.marketmaker.provider.model.MakerModels.MarketMakerStrategyDefinition>
            definitions();

    com.surprising.marketmaker.provider.model.MakerModels.MarketMakerStrategyDefinition
            saveDefinition(
                    com.surprising.marketmaker.provider.model.MakerModels
                                    .MarketMakerStrategyDefinition
                            definition);

    List<StrategyConfigOverride> findAll();

    Optional<StrategyConfigOverride> find(ProductLine productLine, String strategyId);

    StrategyConfigOverride save(StrategyConfigOverride override);

    void delete(ProductLine productLine, String strategyId);
}
