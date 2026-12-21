package com.surprising.trading.order.service;

import com.surprising.price.consumer.LatestMarkPriceCache;
import com.surprising.price.consumer.config.MarkPriceConsumerProperties;
import com.surprising.product.api.ProductLine;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.health.contributor.*;
import org.springframework.stereotype.Component;

@Component("markPriceReadiness")
@RequiredArgsConstructor
public class MarkPriceReadinessHealthIndicator implements HealthIndicator {
    private final LatestMarkPriceCache cache;
    private final MarkPriceConsumerProperties properties;

    @Override
    public Health health() {
        List<String> requiredSymbols = properties.getRequiredInstrumentIds();
        List<String> missingSymbols =
                requiredSymbols.stream()
                        .filter(instrumentId -> cache.fresh(instrumentId).isEmpty())
                        .toList();
        ProductLine productLine = properties.getProductLine();
        boolean ready = missingSymbols.isEmpty();
        Health.Builder builder = ready ? Health.up() : Health.outOfService();
        return builder.withDetail("productLine", productLine.name())
                .withDetail("requiredSymbols", requiredSymbols.size())
                .withDetail("readySymbols", requiredSymbols.size() - missingSymbols.size())
                .withDetail("missingSymbols", missingSymbols)
                .build();
    }
}
