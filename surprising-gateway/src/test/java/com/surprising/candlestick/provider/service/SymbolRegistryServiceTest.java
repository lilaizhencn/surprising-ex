package com.surprising.candlestick.provider.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.candlestick.provider.config.CandlestickProperties;
import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SymbolRegistryServiceTest {

    @Test
    void instrumentSnapshotIsTheOnlySymbolSource() {
        CandlestickProperties properties = new CandlestickProperties();
        InstrumentSnapshotCache cache =
                cache(
                        ProductLine.LINEAR_PERPETUAL,
                        instrument("1", 2L, ContractType.LINEAR_PERPETUAL),
                        instrument("2", 3L, ContractType.LINEAR_PERPETUAL));
        SymbolRegistryService service = service(properties, cache);

        service.refresh();

        assertThat(service.isEnabled("1")).isTrue();
        assertThat(service.isEnabled("2")).isTrue();
    }

    @Test
    void instrumentSnapshotFiltersByProductLineWhenProductTopicsAreEnabled() {
        CandlestickProperties properties = new CandlestickProperties();
        properties.getKafka().setProductLine(ProductLine.LINEAR_DELIVERY);
        SymbolRegistryService service =
                service(
                        properties,
                        cache(
                                ProductLine.LINEAR_DELIVERY,
                                instrument("46", 7L, ContractType.LINEAR_DELIVERY)));

        service.refresh();

        assertThat(service.isEnabled("46")).isTrue();
    }

    @Test
    void symbolsOutsideInstrumentSnapshotAreRejected() {
        CandlestickProperties properties = new CandlestickProperties();
        SymbolRegistryService service =
                service(
                        properties,
                        cache(
                                ProductLine.LINEAR_PERPETUAL,
                                instrument("1", 2L, ContractType.LINEAR_PERPETUAL)));

        service.refresh();

        assertThat(service.isEnabled("1")).isTrue();
        assertThat(service.isEnabled("2")).isFalse();
    }

    private SymbolRegistryService service(
            CandlestickProperties properties, InstrumentSnapshotCache cache) {
        return new SymbolRegistryService(properties, cache);
    }

    private InstrumentSnapshotCache cache(
            ProductLine productLine, InstrumentResponse... instruments) {
        InstrumentSnapshotCache cache = new InstrumentSnapshotCache();
        cache.replace(productLine, List.of(instruments), Map.of());
        return cache;
    }

    private InstrumentResponse instrument(
            String instrumentId, long version, ContractType contractType) {
        Instant now = Instant.parse("2026-07-31T00:00:00Z");
        return new InstrumentResponse(
                Integer.parseInt(instrumentId),
                3,
                1,
                1,
                3,
                instrumentId,
                version,
                InstrumentType.PERPETUAL,
                contractType,
                "BTC",
                "USDT",
                "USDT",
                1_000_000L,
                "BTC",
                10L,
                1L,
                1L,
                1_000_000L,
                1L,
                1_000_000_000L,
                1L,
                2,
                0,
                List.of("LIMIT"),
                List.of("GTC"),
                true,
                true,
                true,
                100_000_000L,
                10_000L,
                5_000L,
                100L,
                500L,
                1_000_000_000L,
                300_000L,
                250_000_000L,
                8,
                100L,
                3_000L,
                -3_000L,
                10_000_000L,
                3,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                InstrumentStatus.TRADING,
                now,
                now,
                now,
                List.of(),
                List.of());
    }
}
