package com.surprising.price.index.service;

import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.common.*;
import com.surprising.price.index.client.ExternalSpotPriceClient;
import com.surprising.price.index.config.IndexPriceProperties;
import com.surprising.price.index.model.SourceQuote;
import com.surprising.price.mark.service.MarkPriceService;
import com.surprising.realtime.api.RealtimeJsonPublisher;
import com.surprising.trading.api.utils.Guards;
import java.time.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.*;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class IndexPriceService {
    private final RealtimeJsonPublisher realtime;
    private static final String SEQUENCE_MODULE = "price-index";
    private final IndexPriceProperties properties;
    private final IndexInstrumentConfigService indexInstrumentConfigService;
    private final ExternalSpotPriceClient externalSpotPriceClient;
    private final LatestSourceQuoteStore latestSourceQuoteStore;
    private final IndexPriceCalculator indexPriceCalculator;
    private final PriceLeaseRepository leaseRepository;
    private final PriceSequenceRepository sequenceRepository;
    private final LatestIndexPriceCache latestIndexPriceCache;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final MarkPriceService markPriceService;
    private final String nodeId;

    @Autowired
    public IndexPriceService(
            IndexPriceProperties properties,
            IndexInstrumentConfigService indexInstrumentConfigService,
            ExternalSpotPriceClient externalSpotPriceClient,
            LatestSourceQuoteStore latestSourceQuoteStore,
            IndexPriceCalculator indexPriceCalculator,
            PriceLeaseRepository leaseRepository,
            PriceSequenceRepository sequenceRepository,
            LatestIndexPriceCache latestIndexPriceCache,
            @Qualifier("indexKafkaTemplate") KafkaTemplate<String, Object> kafkaTemplate,
            MarkPriceService markPriceService,
            @Autowired(required = false) RealtimeJsonPublisher realtime) {
        this.realtime = realtime;
        this.properties = properties;
        this.indexInstrumentConfigService = indexInstrumentConfigService;
        this.externalSpotPriceClient = externalSpotPriceClient;
        this.latestSourceQuoteStore = latestSourceQuoteStore;
        this.indexPriceCalculator = indexPriceCalculator;
        this.leaseRepository = leaseRepository;
        this.sequenceRepository = sequenceRepository;
        this.latestIndexPriceCache = latestIndexPriceCache;
        this.kafkaTemplate = kafkaTemplate;
        this.markPriceService = markPriceService;
        this.nodeId = resolveNodeId(properties.getCoordination().getNodeId());
    }

    public void pollAndPublish() {
        for (IndexPriceProperties.SymbolConfig symbolConfig :
                indexInstrumentConfigService.symbols()) {
            try {
                publishSymbol(symbolConfig);
            } catch (Exception ex) {
                log.error(
                        "Failed to publish index price for instrumentId={}",
                        symbolConfig.getInstrumentId(),
                        ex);
            }
        }
    }

    private void publishSymbol(IndexPriceProperties.SymbolConfig symbolConfig) {
        String instrumentId = normalizeSymbol(symbolConfig.getInstrumentId());
        if (!ownsSymbol(instrumentId)) {
            return;
        }
        Instant now = Instant.now();
        List<CompletableFuture<SourceQuote>> futures =
                symbolConfig.getSources().stream()
                        .map(source -> websocketQuoteOrRest(instrumentId, source, now))
                        .toList();
        List<SourceQuote> quotes = futures.stream().map(CompletableFuture::join).toList();
        long sequence = sequenceRepository.next(SEQUENCE_MODULE, instrumentId);
        IndexPriceEvent event =
                indexPriceCalculator.calculate(
                        instrumentId,
                        sequence,
                        symbolConfig.getMinValidSources(),
                        quotes,
                        Instant.now());
        latestIndexPriceCache.update(event);
        markPriceService.acceptIndexPrice(event);
        kafkaTemplate.send(
                properties.getKafka().getPriceEventsTopic(),
                instrumentId,
                PricePublishedEvent.index(event));
        if (realtime != null) {
            realtime.publish(
                    properties.getProductLine(),
                    com.surprising.aeron.protocol.CoreProtocolModels.RealtimeFrame.Kind.INDEX,
                    instrumentId,
                    instrumentId,
                    event.sequence(),
                    event.eventTime(),
                    event);
        }
    }

    private boolean ownsSymbol(String instrumentId) {
        if (!properties.getCoordination().isEnabled()) {
            return true;
        }
        return leaseRepository.acquire(
                SEQUENCE_MODULE,
                instrumentId,
                nodeId,
                properties.getCoordination().getLeaseDuration());
    }

    private CompletableFuture<SourceQuote> websocketQuoteOrRest(
            String instrumentId, IndexPriceProperties.SourceConfig source, Instant now) {
        if (properties.getWebSocket().isEnabled() && source.isWebsocketEnabled()) {
            return latestSourceQuoteStore
                    .latest(instrumentId, source)
                    .filter(quote -> freshEnough(quote, now))
                    .map(CompletableFuture::completedFuture)
                    .orElseGet(() ->
                            properties.getWebSocket().isRestFallbackEnabled()
                                    ? externalSpotPriceClient.fetch(source)
                                    : CompletableFuture.completedFuture(
                                            webSocketUnavailable(source, now)));
        }
        return externalSpotPriceClient.fetch(source);
    }

    private boolean freshEnough(SourceQuote quote, Instant now) {
        if (!quote.healthy() || quote.receivedAt() == null) {
            return false;
        }
        Duration age = Duration.between(quote.receivedAt(), now);
        return !age.isNegative()
                && age.compareTo(properties.getCalculation().getMaxSourceAge()) <= 0;
    }

    private SourceQuote webSocketUnavailable(
            IndexPriceProperties.SourceConfig source, Instant now) {
        return new SourceQuote(
                source.getName(),
                source.getSourceSymbol(),
                null,
                null,
                null,
                source.getWeight(),
                SourceStatus.STALE,
                "public WebSocket quote unavailable",
                null,
                now,
                null,
                QuoteTransport.PUBLIC_WEBSOCKET);
    }

    private String resolveNodeId(String configured) {
        if (Guards.hasText(configured)) {
            return configured.trim();
        }
        return "index-" + UUID.randomUUID();
    }

    private String normalizeSymbol(String instrumentId) {
        Guards.rejectIf(
                instrumentId == null
                        || !com.surprising.product.api.utils.InstrumentIds.valid(instrumentId),
                () -> "Invalid instrumentId: " + instrumentId);
        return instrumentId;
    }
}
