package com.surprising.price.mark.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.instrument.provider.service.InstrumentService;
import com.surprising.price.mark.config.MarkPriceProperties;
import com.surprising.price.mark.model.MarkPriceModels.MarkPriceEncoding;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MarkPriceEncodingServiceTest {

    @Test
    void readsEncodingFromTheInstrumentSnapshot() {
        MarkPriceProperties properties = new MarkPriceProperties();
        properties.setProductLine(ProductLine.INVERSE_PERPETUAL);
        InstrumentSnapshotCache cache = new InstrumentSnapshotCache();
        cache.replace(
                ProductLine.INVERSE_PERPETUAL,
                List.of(instrument()),
                Map.of("BTC", 100_000_000L, "USD", 100_000_000L));
        MarkPriceEncodingService service = new MarkPriceEncodingService(properties, cache);

        MarkPriceEncoding encoding = service.encoding("5", 8L);

        assertThat(encoding.instrumentChangeId()).isEqualTo(8L);
        assertThat(encoding.quoteScaleUnits()).isEqualTo(100_000_000L);
        assertThat(encoding.priceTickUnits()).isEqualTo(10L);
        assertThat(encoding.baseScaleUnits()).isEqualTo(100_000_000L);
        assertThat(encoding.quantityStepUnits()).isEqualTo(1L);
    }

    @Test
    void resolvesHistoricalUnitsFromTheLocalInstrumentService() {
        var properties = new MarkPriceProperties();
        properties.setProductLine(ProductLine.INVERSE_PERPETUAL);
        var cache = new InstrumentSnapshotCache();
        cache.replace(
                ProductLine.INVERSE_PERPETUAL,
                List.of(instrument()),
                Map.of("BTC", 100_000_000L, "USD", 100_000_000L));
        var instruments = mock(InstrumentService.class);
        when(instruments.tradeEncoding(ProductLine.INVERSE_PERPETUAL, 5, 7L))
                .thenReturn(new InstrumentTradeEncoding(2, 3, 100, 1000));
        var service = new MarkPriceEncodingService(properties, cache, instruments);
        assertThat(service.encoding("5", 7L)).isEqualTo(new MarkPriceEncoding(7, 1000, 2, 100, 3));
    }

    private InstrumentResponse instrument() {
        Instant now = Instant.parse("2026-07-31T00:00:00Z");
        return new InstrumentResponse(
                5,
                3,
                2,
                2,
                3,
                "BTC-USD",
                8L,
                InstrumentType.PERPETUAL,
                ContractType.INVERSE_PERPETUAL,
                "BTC",
                "USD",
                "USD",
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
