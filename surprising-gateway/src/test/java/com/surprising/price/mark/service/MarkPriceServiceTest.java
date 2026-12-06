package com.surprising.price.mark.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.consumer.LatestMarkPriceCache;
import com.surprising.price.mark.config.MarkPriceProperties;
import com.surprising.price.mark.model.MarkPriceModels.MarkPriceEncoding;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.RealtimeJsonPublisher;
import com.surprising.trading.api.model.TradingApiModels.*;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.ObjectMapper;

class MarkPriceServiceTest {

    @Test
    void doesNotPublishMarkPriceWithoutFreshIndexPrice() throws Exception {
        MarkPriceCoordinationService coordinationService = mock(MarkPriceCoordinationService.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        MarkPriceService service = service(coordinationService, kafkaTemplate);
        ObjectMapper objectMapper = new ObjectMapper();
        Instant now = Instant.now();

        service.acceptBookTicker(
                new PerpBookTickerEvent(
                        "1", new BigDecimal("100.00"), new BigDecimal("100.10"), 1, now));
        service.acceptTrade(
                new PerpTradeEvent(
                        "1", "t1", 1, now, new BigDecimal("100.05"), BigDecimal.ONE, "BUY"));
        supplyMarket(service, now);
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        null,
                        1,
                        PriceStatus.INSUFFICIENT_SOURCES,
                        3,
                        1,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        service.publishMarkPrices();

        verify(kafkaTemplate, never()).send(any(), any(), any());
    }

    @Test
    void doesNotPublishMarkPriceWhenIndexStatusIsNotUsable() throws Exception {
        MarkPriceCoordinationService coordinationService = mock(MarkPriceCoordinationService.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        MarkPriceService service = service(coordinationService, kafkaTemplate);
        ObjectMapper objectMapper = new ObjectMapper();
        Instant now = Instant.now();

        service.acceptBookTicker(
                new PerpBookTickerEvent(
                        "1", new BigDecimal("100.00"), new BigDecimal("100.10"), 1, now));
        service.acceptTrade(
                new PerpTradeEvent(
                        "1", "t1", 1, now, new BigDecimal("100.05"), BigDecimal.ONE, "BUY"));
        supplyMarket(service, now);
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100.00"),
                        1,
                        PriceStatus.INSUFFICIENT_SOURCES,
                        3,
                        1,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        service.publishMarkPrices();

        verify(kafkaTemplate, never()).send(any(), any(), any());
    }

    @Test
    void insufficientIndexPriceReplacesPreviouslyHealthyIndexPrice() throws Exception {
        MarkPriceCoordinationService coordinationService = mock(MarkPriceCoordinationService.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        when(coordinationService.nextSequence("price-mark", "1")).thenReturn(11L);
        MarkPriceService service = service(coordinationService, kafkaTemplate);
        ObjectMapper objectMapper = new ObjectMapper();
        Instant now = Instant.now();

        service.acceptBookTicker(
                new PerpBookTickerEvent(
                        "1", new BigDecimal("100.00"), new BigDecimal("100.10"), 1, now));
        service.acceptTrade(
                new PerpTradeEvent(
                        "1", "t1", 1, now, new BigDecimal("100.05"), BigDecimal.ONE, "BUY"));
        supplyMarket(service, now);
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100.00"),
                        1,
                        PriceStatus.HEALTHY,
                        3,
                        3,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        verify(kafkaTemplate, never()).send(any(), any(), any());
        service.publishMarkPrices();
        verify(kafkaTemplate)
                .send(eq(properties().priceEventsTopic()), eq("1"), any(PricePublishedEvent.class));

        reset(coordinationService, kafkaTemplate);
        supplyMarket(service, now);
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        null,
                        2,
                        PriceStatus.INSUFFICIENT_SOURCES,
                        3,
                        1,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        service.publishMarkPrices();

        verify(kafkaTemplate, never()).send(any(), any(), any());
    }

    @Test
    void publishesMarkPriceAfterFreshIndexPriceArrives() throws Exception {
        MarkPriceCoordinationService coordinationService = mock(MarkPriceCoordinationService.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        when(coordinationService.nextSequence("price-mark", "1")).thenReturn(11L);
        when(coordinationService.currentEncoding("1")).thenReturn(encoding());
        var realtime = mock(RealtimeJsonPublisher.class);
        var corePublisher = mock(MarkPriceCorePublisher.class);
        MarkPriceProperties properties = properties();
        LatestMarkPriceCache cache = mock(LatestMarkPriceCache.class);
        MarkPriceService service =
                new MarkPriceService(
                        properties,
                        new MarkPriceCalculator(properties),
                        coordinationService,
                        kafkaTemplate,
                        cache,
                        realtime,
                        corePublisher);
        ObjectMapper objectMapper = new ObjectMapper();
        Instant now = Instant.now();

        supplyMarket(service, now);
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100.00"),
                        2,
                        PriceStatus.HEALTHY,
                        3,
                        3,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        verify(kafkaTemplate, never()).send(any(), any(), any());
        service.publishMarkPrices();

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(kafkaTemplate)
                .send(eq(properties.priceEventsTopic()), eq("1"), eventCaptor.capture());
        assertThat(eventCaptor.getValue()).isInstanceOf(PricePublishedEvent.class);
        PricePublishedEvent publication = (PricePublishedEvent) eventCaptor.getValue();
        assertThat(publication.generatedAt()).isEqualTo(publication.markPrice().calculatedAt());
        assertThat(publication.markPrice().indexInput().components()).isNotNull();
        MarkPriceEvent event = publication.markPrice().result();
        assertThat(event.instrumentId()).isEqualTo("1");
        assertThat(event.sequence()).isEqualTo(11L);
        assertThat(event.markPrice()).isEqualByComparingTo("100.000000000000000000");
        verify(cache).update(any(MarkPriceEvent.class));
        verify(corePublisher).publish(event);
        verify(realtime)
                .publish(
                        eq(properties.getProductLine()),
                        eq(
                                com.surprising.aeron.protocol.CoreProtocolModels.RealtimeFrame.Kind
                                        .MARK),
                        eq("1"),
                        eq("1"),
                        eq(event.sequence()),
                        eq(event.eventTime()),
                        eq(event));
    }

    @Test
    void usesCurrentInstrumentEncodingAfterPriceTickChanges() {
        MarkPriceCoordinationService coordinationService = mock(MarkPriceCoordinationService.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        when(coordinationService.nextSequence("price-mark", "1")).thenReturn(11L, 12L);
        MarkPriceService service = service(coordinationService, kafkaTemplate);
        when(coordinationService.currentEncoding("1"))
                .thenReturn(
                        encoding(),
                        new MarkPriceEncoding(2L, 100_000_000L, 10_000L, 100_000_000L, 1L));
        Instant now = Instant.now();
        supplyMarket(service, now);
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100.00"),
                        2,
                        PriceStatus.HEALTHY,
                        3,
                        3,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));

        service.publishMarkPrices();
        service.publishMarkPrices();

        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(kafkaTemplate, times(2))
                .send(eq(properties().priceEventsTopic()), eq("1"), events.capture());
        MarkPriceEvent first =
                ((PricePublishedEvent) events.getAllValues().get(0)).markPrice().result();
        MarkPriceEvent second =
                ((PricePublishedEvent) events.getAllValues().get(1)).markPrice().result();
        assertThat(first.instrumentChangeId()).isEqualTo(1L);
        assertThat(second.instrumentChangeId()).isEqualTo(2L);
        assertThat(second.markPriceTicks()).isGreaterThan(first.markPriceTicks());
    }

    @Test
    void publishesMarkPriceToProductSpecificTopicsWhenEnabled() throws Exception {
        MarkPriceCoordinationService coordinationService = mock(MarkPriceCoordinationService.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        when(coordinationService.nextSequence("price-mark", "1")).thenReturn(11L);
        when(coordinationService.currentEncoding("1")).thenReturn(encoding());
        MarkPriceProperties properties = properties();
        properties.getKafka().setProductLine(ProductLine.LINEAR_DELIVERY);
        MarkPriceService service =
                new MarkPriceService(
                        properties,
                        new MarkPriceCalculator(properties),
                        coordinationService,
                        kafkaTemplate,
                        mock(LatestMarkPriceCache.class),
                        (RealtimeJsonPublisher) null,
                        (MarkPriceCorePublisher) null);
        Instant now = Instant.now();

        supplyMarket(service, now);
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100.00"),
                        2,
                        PriceStatus.HEALTHY,
                        3,
                        3,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        verify(kafkaTemplate, never()).send(any(), any(), any());
        service.publishMarkPrices();

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(kafkaTemplate)
                .send(
                        eq("surprising.linear-delivery.price.events.v1"),
                        eq("1"),
                        eventCaptor.capture());
        MarkPriceEvent event = ((PricePublishedEvent) eventCaptor.getValue()).markPrice().result();
        assertThat(event.status()).isEqualTo(PriceStatus.HEALTHY);
    }

    @Test
    void skipsIndexOnlyUnderlyingWithoutMarkPriceEncoding() throws Exception {
        MarkPriceCoordinationService coordinationService = mock(MarkPriceCoordinationService.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        when(coordinationService.currentEncoding("1"))
                .thenThrow(new IllegalStateException("mark price encoding not found for BTC-USDT"));
        MarkPriceProperties properties = properties();
        properties.getKafka().setProductLine(ProductLine.OPTION);
        MarkPriceService service =
                new MarkPriceService(
                        properties,
                        new MarkPriceCalculator(properties),
                        coordinationService,
                        kafkaTemplate,
                        mock(LatestMarkPriceCache.class),
                        (RealtimeJsonPublisher) null,
                        (MarkPriceCorePublisher) null);
        Instant now = Instant.now();

        supplyMarket(service, now);
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100.00"),
                        2,
                        PriceStatus.HEALTHY,
                        3,
                        3,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        service.publishMarkPrices();

        verify(kafkaTemplate, never()).send(any(), any(), any());
    }

    @Test
    void startsFromValidIndexWithoutInventingMarketInputs() {
        var coordination = mock(MarkPriceCoordinationService.class);
        when(coordination.nextSequence("price-mark", "1")).thenReturn(1L);
        KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
        var service = service(coordination, kafka);
        Instant now = Instant.now();
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100"),
                        1,
                        PriceStatus.HEALTHY,
                        3,
                        3,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        service.publishMarkPrices();
        var capture = ArgumentCaptor.forClass(Object.class);
        verify(kafka).send(any(), any(), capture.capture());
        var publication = ((PricePublishedEvent) capture.getValue()).markPrice();
        var result = publication.result();
        assertThat(result.status()).isEqualTo(PriceStatus.DEGRADED);
        assertThat(result.markPrice()).isEqualByComparingTo(result.price1());
        assertThat(result.bestBidPrice()).isNull();
        assertThat(result.bestAskPrice()).isNull();
        assertThat(result.price2()).isNull();
        assertThat(result.basisAverage()).isNull();
        assertThat(result.lastTradePrice()).isNull();
        assertThat(publication.bookInput()).isNull();
        assertThat(publication.tradeInput()).isNull();
    }

    @Test
    void realBasisChangesMarkAndEmptyBookReturnsToExplicitStartingRule() {
        var coordination = mock(MarkPriceCoordinationService.class);
        when(coordination.nextSequence("price-mark", "1")).thenReturn(1L);
        KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
        var service = service(coordination, kafka);
        Instant now = Instant.now();
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100"),
                        1,
                        PriceStatus.HEALTHY,
                        3,
                        3,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        service.acceptBookTicker(
                new PerpBookTickerEvent("1", new BigDecimal("101"), new BigDecimal("103"), 2, now));
        service.acceptBookTicker(new PerpBookTickerEvent("1", null, null, 1, now));
        service.acceptTrade(
                new PerpTradeEvent(
                        "1", "t1", 2, now, new BigDecimal("101"), BigDecimal.ONE, "BUY"));
        service.acceptTrade(
                new PerpTradeEvent(
                        "1", "t2", 2, now, new BigDecimal("102"), BigDecimal.ONE, "BUY"));
        service.acceptTrade(
                new PerpTradeEvent(
                        "1", "older", 1, now, new BigDecimal("100"), BigDecimal.ONE, "BUY"));
        service.publishMarkPrices();
        var capture = ArgumentCaptor.forClass(Object.class);
        verify(kafka).send(any(), any(), capture.capture());
        var result = ((PricePublishedEvent) capture.getValue()).markPrice().result();
        assertThat(result.markPrice()).isEqualByComparingTo("102");
        assertThat(result.basisAverage()).isEqualByComparingTo("2");
        service.acceptBookTicker(new PerpBookTickerEvent("1", null, null, 3, now));
        reset(kafka);
        service.publishMarkPrices();
        var restart = ArgumentCaptor.forClass(Object.class);
        verify(kafka).send(any(), any(), restart.capture());
        var restarted = ((PricePublishedEvent) restart.getValue()).markPrice().result();
        assertThat(restarted.status()).isEqualTo(PriceStatus.DEGRADED);
        assertThat(restarted.markPrice()).isEqualByComparingTo(restarted.price1());
        assertThat(restarted.bestBidPrice()).isNull();
        assertThat(restarted.basisAverage()).isNull();
    }

    @Test
    void retainsOldRealTradeAsDegradedWithItsOriginalTimestamp() {
        var coordination = mock(MarkPriceCoordinationService.class);
        when(coordination.nextSequence("price-mark", "1")).thenReturn(1L);
        KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
        var service = service(coordination, kafka);
        Instant now = Instant.now();
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100"),
                        1,
                        PriceStatus.HEALTHY,
                        3,
                        3,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        service.acceptBookTicker(
                new PerpBookTickerEvent("1", new BigDecimal("101"), new BigDecimal("103"), 1, now));
        service.acceptTrade(
                new PerpTradeEvent(
                        "1",
                        "actual",
                        5,
                        now.minusSeconds(60),
                        new BigDecimal("102"),
                        BigDecimal.ONE,
                        "BUY"));
        service.publishMarkPrices();
        var capture = ArgumentCaptor.forClass(Object.class);
        verify(kafka).send(any(), any(), capture.capture());
        var publication = ((PricePublishedEvent) capture.getValue()).markPrice();
        assertThat(publication.result().status()).isEqualTo(PriceStatus.DEGRADED);
        assertThat(publication.result().lastTradePrice()).isEqualByComparingTo("102");
        assertThat(publication.tradeInput().tradeTime()).isEqualTo(now.minusSeconds(60));
    }

    @Test
    void transportGapImmediatelyInvalidatesOldBookTradeAndBasisUntilFreshInputsArrive() {
        var coordination = mock(MarkPriceCoordinationService.class);
        when(coordination.nextSequence("price-mark", "1")).thenReturn(1L);
        KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
        var service = service(coordination, kafka);
        Instant now = Instant.now();
        service.acceptIndexPrice(
                new IndexPriceEvent(
                        "1",
                        new BigDecimal("100"),
                        1,
                        PriceStatus.HEALTHY,
                        3,
                        3,
                        BigDecimal.valueOf(3),
                        now,
                        List.of()));
        supplyMarket(service, now);
        assertThat(service.inputs("1").bookUsable()).isTrue();
        assertThat(service.inputs("1").tradeUsable()).isTrue();
        service.marketContinuityLost();
        assertThat(service.inputs("1").book()).isNull();
        assertThat(service.inputs("1").lastTrade()).isNull();
        service.publishMarkPrices();
        var capture = ArgumentCaptor.forClass(Object.class);
        verify(kafka).send(any(), any(), capture.capture());
        var publication = ((PricePublishedEvent) capture.getValue()).markPrice();
        assertThat(publication.result().status()).isEqualTo(PriceStatus.DEGRADED);
        assertThat(publication.bookInput()).isNull();
        assertThat(publication.tradeInput()).isNull();
        assertThat(publication.result().basisAverage()).isNull();
        service.resetMarketInputs();
        assertThat(service.inputs("1").book()).isNull();
        assertThat(service.inputs("1").lastTrade()).isNull();
        supplyMarket(service, now);
        assertThat(service.inputs("1").bookUsable()).isTrue();
        assertThat(service.inputs("1").tradeUsable()).isTrue();
    }

    private static void supplyMarket(MarkPriceService service, Instant now) {
        service.acceptBookTicker(
                new PerpBookTickerEvent(
                        "1", new BigDecimal("99.99"), new BigDecimal("100.01"), 1, now));
        service.acceptTrade(
                new PerpTradeEvent(
                        "1", "real", 1, now, new BigDecimal("100"), BigDecimal.ONE, "BUY"));
    }

    private MarkPriceService service(
            MarkPriceCoordinationService coordinationService,
            KafkaTemplate<String, Object> kafkaTemplate) {
        MarkPriceProperties properties = properties();
        when(coordinationService.currentEncoding("1")).thenReturn(encoding());
        return new MarkPriceService(
                properties,
                new MarkPriceCalculator(properties),
                coordinationService,
                kafkaTemplate,
                mock(LatestMarkPriceCache.class),
                (RealtimeJsonPublisher) null,
                (MarkPriceCorePublisher) null);
    }

    private MarkPriceEncoding encoding() {
        return new MarkPriceEncoding(1L, 100_000_000L, 1_000_000L, 100_000_000L, 1L);
    }

    private MarkPriceProperties properties() {
        MarkPriceProperties properties = new MarkPriceProperties();
        properties.getCoordination().setEnabled(false);
        properties.getCalculation().setMaxInputAge(Duration.ofSeconds(5));
        return properties;
    }
}
