package com.surprising.candlestick.provider.config;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.aggregation.*;
import com.surprising.candlestick.provider.model.CandleSnapshot;
import com.surprising.candlestick.provider.repository.PostgresCandleSink;
import com.surprising.candlestick.provider.service.*;
import com.surprising.gateway.provider.config.KafkaBootstrapServers;
import com.surprising.realtime.provider.RealtimeRouter;
import com.surprising.trading.api.model.TradingApiModels.PublicTradeEvent;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.Serde;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.kstream.Named;
import org.apache.kafka.streams.kstream.Produced;
import org.apache.kafka.streams.state.Stores;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.kafka.annotation.EnableKafkaStreams;
import org.springframework.kafka.config.*;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.support.serializer.JacksonJsonSerde;

@Configuration
@EnableKafkaStreams
/**
 * Builds the product-line-isolated Kafka Streams topology for K-line aggregation.
 *
 * <p>The topology consumes the shared trade topic, updates RocksDB-backed state stores, emits
 * candle update events, and periodically lets the processor flush dirty snapshots to PostgreSQL.
 */
public class CandlestickStreamConfiguration {
    private final RealtimeRouter realtime;
    private final tools.jackson.databind.ObjectMapper objectMapper;

    @Value("${spring.kafka.bootstrap-servers:localhost:9092}")
    private String defaultBootstrapServers = "localhost:9092";

    public CandlestickStreamConfiguration(
            @org.springframework.beans.factory.annotation.Autowired(required = false)
                    RealtimeRouter realtime,
            tools.jackson.databind.ObjectMapper objectMapper) {
        this.realtime = realtime;
        this.objectMapper = objectMapper;
    }

    @Bean
    public KafkaAdmin candleKafkaAdmin(CandlestickProperties properties) {
        return new KafkaAdmin(
                Map.of(
                        AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                        KafkaBootstrapServers.resolve(
                                properties.getKafka().getBootstrapServers(),
                                defaultBootstrapServers)));
    }

    @Bean
    public NewTopic candleEventsTopic(CandlestickProperties properties) {
        // 分区由 Kafka 部署决定，启动服务不得把已有 Topic 强制扩成 32 个分区。
        return TopicBuilder.name(properties.getKafka().getCandleTopic()).build();
    }

    // Streams must not depend on the first trade arriving to create its input topic.
    @Bean
    public NewTopic candleTradeSourceTopic(CandlestickProperties properties) {
        return TopicBuilder.name(properties.getKafka().getTradeTopic()).build();
    }

    @Bean
    public org.springframework.boot.health.contributor.HealthIndicator candleStreamsHealthIndicator(
            org.springframework.kafka.config.StreamsBuilderFactoryBean factory) {
        return () -> {
            var streams = factory.getKafkaStreams();
            var state = streams == null ? null : streams.state();
            var health =
                    state == org.apache.kafka.streams.KafkaStreams.State.RUNNING
                            ? org.springframework.boot.health.contributor.Health.up()
                            : org.springframework.boot.health.contributor.Health.down();
            return health.withDetail("state", state == null ? "NOT_STARTED" : state.name()).build();
        };
    }

    /** Shared Streams configuration for all nodes in the same deployment group. */
    @Bean(name = "defaultKafkaStreamsConfig")
    public KafkaStreamsConfiguration defaultKafkaStreamsConfig(CandlestickProperties properties) {
        Map<String, Object> config = new HashMap<>();
        config.put(StreamsConfig.APPLICATION_ID_CONFIG, properties.getKafka().getApplicationId());
        config.put(
                StreamsConfig.BOOTSTRAP_SERVERS_CONFIG,
                KafkaBootstrapServers.resolve(
                        properties.getKafka().getBootstrapServers(), defaultBootstrapServers));
        config.put(StreamsConfig.NUM_STREAM_THREADS_CONFIG, properties.getStream().getThreads());
        config.put(StreamsConfig.STATE_DIR_CONFIG, properties.getStream().getStateDir());
        config.put(
                StreamsConfig.COMMIT_INTERVAL_MS_CONFIG,
                properties.getStream().getCommitInterval().toMillis());
        config.put(StreamsConfig.STATESTORE_CACHE_MAX_BYTES_CONFIG, 4 * 1024 * 1024L);
        config.put(StreamsConfig.PROCESSING_GUARANTEE_CONFIG, StreamsConfig.EXACTLY_ONCE_V2);
        config.put(
                StreamsConfig.ROCKSDB_CONFIG_SETTER_CLASS_CONFIG, CandlestickRocksDbConfig.class);
        config.put(StreamsConfig.DEFAULT_KEY_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
        config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        configureRocksDb(properties, config);
        return new KafkaStreamsConfiguration(config);
    }

    private void configureRocksDb(CandlestickProperties properties, Map<String, Object> config) {
        CandlestickProperties.Rocksdb rocksdb = properties.getRocksdb();
        config.put(
                CandlestickRocksDbConfig.BLOCK_CACHE_SIZE_BYTES_CONFIG,
                rocksdb.getBlockCacheSize().toBytes());
        config.put(
                CandlestickRocksDbConfig.WRITE_BUFFER_SIZE_BYTES_CONFIG,
                rocksdb.getWriteBufferSize().toBytes());
        config.put(
                CandlestickRocksDbConfig.WRITE_BUFFER_MANAGER_SIZE_BYTES_CONFIG,
                rocksdb.getWriteBufferManagerSize().toBytes());
        config.put(
                CandlestickRocksDbConfig.MAX_WRITE_BUFFER_NUMBER_CONFIG,
                rocksdb.getMaxWriteBufferNumber());
        config.put(
                CandlestickRocksDbConfig.BLOCK_SIZE_BYTES_CONFIG, rocksdb.getBlockSize().toBytes());
        config.put(
                CandlestickRocksDbConfig.MAX_BACKGROUND_JOBS_CONFIG,
                rocksdb.getMaxBackgroundJobs());
        config.put(
                CandlestickRocksDbConfig.TARGET_FILE_SIZE_BASE_BYTES_CONFIG,
                rocksdb.getTargetFileSizeBase().toBytes());
        config.put(
                CandlestickRocksDbConfig.BYTES_PER_SYNC_CONFIG,
                rocksdb.getBytesPerSync().toBytes());
        config.put(CandlestickRocksDbConfig.COMPRESSION_TYPE_CONFIG, rocksdb.getCompressionType());
        config.put(
                CandlestickRocksDbConfig.BLOOM_FILTER_ENABLED_CONFIG,
                rocksdb.isBloomFilterEnabled());
        config.put(
                CandlestickRocksDbConfig.BLOOM_FILTER_BITS_PER_KEY_CONFIG,
                rocksdb.getBloomFilterBitsPerKey());
    }

    /**
     * Wires state stores and the processor. The output stream is the input for WebSocket/fanout
     * services, not a direct client connection from this service.
     */
    @Bean
    public KStream<String, CandleUpdatedEvent> candlestickTopology(
            StreamsBuilder streamsBuilder,
            CandlestickProperties properties,
            PostgresCandleSink candleSink,
            SymbolRegistryService symbolRegistryService,
            PublicTradeEventMapper tradeEventMapper,
            CandleHotCache hotCache,
            com.surprising.candlestick.provider.repository.CandleQueryRepository minutes) {
        Serde<PublicTradeEvent> tradeSerde = jsonSerde(PublicTradeEvent.class);
        Serde<CandleUpdatedEvent> updateSerde = jsonSerde(CandleUpdatedEvent.class);
        Serde<CandleAccumulator> accumulatorSerde = jsonSerde(CandleAccumulator.class);
        Serde<CandleSnapshot> snapshotSerde = jsonSerde(CandleSnapshot.class);
        Serde<CandleRollupAccumulator> rollupSerde = jsonSerde(CandleRollupAccumulator.class);
        // Persistent stores are backed by RocksDB and restored from Kafka Streams changelog topics.
        streamsBuilder.addStateStore(
                Stores.keyValueStoreBuilder(
                        Stores.persistentKeyValueStore(CandleStores.CANDLE_STORE),
                        Serdes.String(),
                        accumulatorSerde));
        streamsBuilder.addStateStore(
                Stores.keyValueStoreBuilder(
                        Stores.persistentKeyValueStore(CandleStores.DIRTY_STORE),
                        Serdes.String(),
                        snapshotSerde));
        streamsBuilder.addStateStore(
                Stores.keyValueStoreBuilder(
                        Stores.persistentKeyValueStore(CandleStores.CLOSED_M1_WATERMARK_STORE),
                        Serdes.String(),
                        Serdes.Long()));
        streamsBuilder.addStateStore(
                Stores.keyValueStoreBuilder(
                        Stores.persistentKeyValueStore(CandleStores.DEDUPE_STORE),
                        Serdes.String(),
                        Serdes.Long()));
        streamsBuilder.addStateStore(
                Stores.keyValueStoreBuilder(
                        Stores.persistentKeyValueStore(CandleStores.SEQUENCE_STORE),
                        Serdes.String(),
                        Serdes.Long()));
        streamsBuilder.addStateStore(
                Stores.keyValueStoreBuilder(
                        Stores.persistentKeyValueStore(CandleStores.ROLLUP_STORE),
                        Serdes.String(),
                        rollupSerde));
        streamsBuilder.addStateStore(
                Stores.keyValueStoreBuilder(
                        Stores.persistentKeyValueStore(CandleStores.ROLLUP_SEEN_STORE),
                        Serdes.String(),
                        Serdes.Long()));
        streamsBuilder.addStateStore(
                Stores.keyValueStoreBuilder(
                        Stores.persistentKeyValueStore(CandleStores.ROLLUP_WATERMARK_STORE),
                        Serdes.String(),
                        Serdes.Long()));
        KStream<String, CandleUpdatedEvent> updates =
                streamsBuilder.stream(
                                properties.getKafka().getTradeTopic(),
                                Consumed.with(Serdes.String(), tradeSerde))
                        .process(
                                () ->
                                        new CandleAggregationProcessor(
                                                properties,
                                                candleSink,
                                                symbolRegistryService,
                                                tradeEventMapper,
                                                hotCache),
                                Named.as("candlestick-aggregator"),
                                CandleStores.CANDLE_STORE,
                                CandleStores.DIRTY_STORE,
                                CandleStores.CLOSED_M1_WATERMARK_STORE,
                                CandleStores.DEDUPE_STORE,
                                CandleStores.SEQUENCE_STORE);
        updates.to(
                properties.getKafka().getCandleTopic(),
                Produced.with(Serdes.String(), updateSerde));
        updates.foreach((key, event) -> {
            publishCandle(properties, event);
        });
        KStream<String, CandleUpdatedEvent> rollups =
                streamsBuilder.stream(
                                properties.getKafka().getCandleTopic(),
                                Consumed.with(Serdes.String(), updateSerde))
                        .filter(
                                (key, event) ->
                                        event != null
                                                && CandlePeriod.M1.code().equals(event.period()),
                                Named.as("one-minute-candle-snapshots"))
                        .process(
                                () -> new CandleRollupProcessor(properties, hotCache, minutes),
                                Named.as("candlestick-rollup"),
                                CandleStores.ROLLUP_STORE,
                                CandleStores.ROLLUP_SEEN_STORE,
                                CandleStores.ROLLUP_WATERMARK_STORE);
        rollups.to(
                properties.getKafka().getCandleTopic(),
                Produced.with(Serdes.String(), updateSerde));
        rollups.foreach((key, event) -> {
            publishCandle(properties, event);
        });
        return updates;
    }

    private void publishCandle(CandlestickProperties properties, CandleUpdatedEvent event) {
        if (realtime != null) {
            realtime.offer(
                    new com.surprising.aeron.protocol.CoreProtocolModels.RealtimeFrame(
                            properties.getProductLine(),
                            com.surprising.aeron.protocol.CoreProtocolModels.RealtimeFrame.Kind
                                    .CANDLE,
                            0,
                            Math.max(0, event.emittedAt().toEpochMilli()),
                            0,
                            event.eventTime().toEpochMilli(),
                            0,
                            event.instrumentId(),
                            event.period(),
                            objectMapper.writeValueAsBytes(event)));
        }
    }

    private <T> JacksonJsonSerde<T> jsonSerde(Class<T> type) {
        JacksonJsonSerde<T> serde = new JacksonJsonSerde<>(type);
        serde.ignoreTypeHeaders();
        serde.noTypeInfo();
        return serde;
    }
}
