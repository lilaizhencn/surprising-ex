package com.surprising.marketmaker.provider.config;

import com.surprising.product.api.ProductLine;
import jakarta.validation.constraints.AssertTrue;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(
        prefix = "surprising.market-maker.infrastructure",
        ignoreUnknownFields = false)
public class MarketMakerInfrastructureProperties {
    private ProductLine productLine;
    private List<ProductLine> productLines = new ArrayList<>();
    private String nodeId;

    @AssertTrue(message = "productLine or productLines must be configured")
    public boolean isProductLineConfigured() {
        return !resolvedProductLines().isEmpty();
    }

    public Set<ProductLine> resolvedProductLines() {
        var resolved = new LinkedHashSet<ProductLine>();
        if (productLine != null) {
            resolved.add(productLine);
        }
        if (productLines != null) {
            for (ProductLine line : productLines) {
                if (line != null) {
                    resolved.add(line);
                }
            }
        }
        return Collections.unmodifiableSet(resolved);
    }

    public ProductLine primaryProductLine() {
        if (productLine != null) {
            return productLine;
        }
        Set<ProductLine> resolved = resolvedProductLines();
        return resolved.isEmpty() ? null : resolved.iterator().next();
    }
}
