package com.surprising.marketmaker.provider.store;

import com.surprising.marketmaker.provider.config.*;
import com.surprising.marketmaker.provider.exception.MarketMakerSettingsConflictException;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Owns versioned settings for this process only. Copies isolate mutable HTTP/configuration objects.
 */
@Component
public class MarketMakerBusinessSettingsStore {
    private final ObjectMapper json;
    private final java.util.Map<ProductLine, java.util.concurrent.atomic.AtomicReference<Settings>>
            byProduct;

    public MarketMakerBusinessSettingsStore(MarketMakerProperties properties, ObjectMapper json) {
        this.json = json;
        var initial =
                new Settings(
                        new MarketMakerBusinessSettings(
                                properties.getEngine(),
                                properties.getQuoting(),
                                properties.getRisk(),
                                properties.getTrade(),
                                properties.getReferenceMarket()),
                        1,
                        "SYSTEM:YAML",
                        "Startup YAML configuration",
                        Instant.now());
        var configured = properties.configuredProductLines();
        var map =
                new java.util.EnumMap<
                        ProductLine, java.util.concurrent.atomic.AtomicReference<Settings>>(
                        ProductLine.class);
        for (ProductLine line : configured) {
            map.put(line, new java.util.concurrent.atomic.AtomicReference<>(copy(initial)));
        }
        this.byProduct = java.util.Collections.unmodifiableMap(map);
    }

    public Settings load(ProductLine line) {
        return copy(requireSlot(line).get());
    }

    public Settings save(
            ProductLine line,
            MarketMakerBusinessSettings settings,
            long expectedVersion,
            String admin,
            String reason) {
        var slot = requireSlot(line);
        while (true) {
            Settings previous = slot.get();
            if (expectedVersion != previous.version()) {
                throw new MarketMakerSettingsConflictException("做市公共设置已更新，请重新加载");
            }
            Settings next =
                    copy(
                            new Settings(
                                    settings,
                                    Math.addExact(previous.version(), 1),
                                    admin,
                                    reason,
                                    Instant.now()));
            if (slot.compareAndSet(previous, next)) {
                return copy(next);
            }
        }
    }

    private java.util.concurrent.atomic.AtomicReference<Settings> requireSlot(ProductLine line) {
        var slot = line == null ? null : byProduct.get(line);
        if (slot == null) {
            throw new IllegalArgumentException(
                    "maker settings productLine is not configured on this node: " + line);
        }
        return slot;
    }

    private Settings copy(Settings value) {
        return json.readValue(json.writeValueAsBytes(value), Settings.class);
    }

    public record Settings(
            MarketMakerBusinessSettings settings,
            long version,
            String updatedBy,
            String reason,
            Instant updatedAt) {}
}
