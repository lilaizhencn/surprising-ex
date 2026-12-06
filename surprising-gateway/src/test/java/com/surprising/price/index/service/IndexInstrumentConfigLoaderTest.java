package com.surprising.price.index.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.price.index.config.IndexPriceProperties;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class IndexInstrumentConfigLoaderTest {

    @Test
    void snapshotSelectsPerpetualInstrumentsAndAggregatesCurrentSources() {
        IndexPriceProperties properties = new IndexPriceProperties();
        InstrumentSnapshotCache cache = new InstrumentSnapshotCache();
        cache.replace(
                ProductLine.LINEAR_PERPETUAL,
                List.of(instrument("1", 7L, true), instrument("2", 3L, false)));
        IndexInstrumentConfigLoader loader = new IndexInstrumentConfigLoader(properties, cache);

        List<IndexPriceProperties.SymbolConfig> loaded = loader.load();

        assertThat(loaded).hasSize(1);
        assertThat(loaded.getFirst().getInstrumentId()).isEqualTo("1");
        assertThat(loaded.getFirst().getMinValidSources()).isEqualTo(2);
        assertThat(loaded.getFirst().getSources()).hasSize(1);
        assertThat(loaded.getFirst().getSources().getFirst().getWeight())
                .isEqualByComparingTo("1.000000");
    }

    @Test
    void productSnapshotSelectsConfiguredContractType() {
        IndexPriceProperties properties = new IndexPriceProperties();
        properties.getKafka().setProductLine(ProductLine.LINEAR_DELIVERY);
        InstrumentSnapshotCache cache = new InstrumentSnapshotCache();
        cache.replace(ProductLine.LINEAR_DELIVERY, List.of());
        IndexInstrumentConfigLoader loader = new IndexInstrumentConfigLoader(properties, cache);

        assertThat(loader.load()).isEmpty();
    }

    @Test
    void readinessInstrumentIdsDoNotExcludeNewlyListedContracts() {
        IndexPriceProperties properties = new IndexPriceProperties();
        properties.setRequiredInstrumentIds(List.of("1"));
        InstrumentSnapshotCache cache = new InstrumentSnapshotCache();
        cache.replace(
                ProductLine.LINEAR_PERPETUAL,
                List.of(instrument("1", 7L, true), instrument("2", 3L, true)));
        IndexInstrumentConfigLoader loader = new IndexInstrumentConfigLoader(properties, cache);

        assertThat(loader.load())
                .extracting(IndexPriceProperties.SymbolConfig::getInstrumentId)
                .containsExactly("1", "2");
    }

    @ParameterizedTest
    @EnumSource(
            value = ContractType.class,
            names = {"LINEAR_DELIVERY", "INVERSE_DELIVERY"})
    void deliveryKeepsItsIndexSourceWhileSettlingAndRemovesItWhenClosed(ContractType type) {
        var properties = new IndexPriceProperties();
        properties.getKafka().setProductLine(type.productLine());
        var cache = new InstrumentSnapshotCache();
        cache.replace(
                type.productLine(),
                List.of(instrument("73", 7L, true, type, InstrumentStatus.SETTLING)));
        var loader = new IndexInstrumentConfigLoader(properties, cache);
        assertThat(loader.load())
                .extracting(IndexPriceProperties.SymbolConfig::getInstrumentId)
                .containsExactly("73");
        cache.replace(
                type.productLine(),
                List.of(instrument("73", 8L, true, type, InstrumentStatus.CLOSED)));
        assertThat(loader.load()).isEmpty();
    }

    private IndexSourceConfig source() {
        return new IndexSourceConfig(
                "BINANCE",
                true,
                "https://api.binance.com",
                "/ticker",
                "BTCUSDT",
                "BINANCE",
                "USDT",
                "USDT",
                null,
                null,
                null,
                "DISCOUNT",
                "MULTIPLY",
                500_000L,
                true,
                "wss://stream.binance.com",
                "{}",
                "BINANCE",
                1_000_000L);
    }

    private InstrumentResponse instrument(String instrumentId, long version, boolean withSource) {
        return instrument(
                instrumentId,
                version,
                withSource,
                ContractType.LINEAR_PERPETUAL,
                InstrumentStatus.TRADING);
    }

    private InstrumentResponse instrument(
            String instrumentId,
            long version,
            boolean withSource,
            ContractType type,
            InstrumentStatus status) {
        Instant now = Instant.parse("2026-07-31T00:00:00Z");
        return new InstrumentResponse(
                Integer.parseInt(instrumentId),
                3,
                1,
                1,
                3,
                instrumentId,
                version,
                type.productLine().isDeliveryProduct()
                        ? InstrumentType.DELIVERY
                        : InstrumentType.PERPETUAL,
                type,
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
                withSource ? 2 : 3,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                status,
                now,
                now,
                now,
                List.of(),
                withSource ? List.of(source()) : List.of());
    }
}
