package com.surprising.price.mark.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.product.api.ProductLine;
import java.time.Duration;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.JacksonJsonSerializer;
import org.springframework.test.util.ReflectionTestUtils;

class MarkKafkaConfigurationTest {

    @Test
    void defaultsToLinearPerpetualTopics() {
        MarkPriceProperties properties = new MarkPriceProperties();

        assertThat(properties.getKafka().getGroupId())
                .isEqualTo("surprising-linear-perp-mark-price-v1");
        assertThat(properties.bookTickerTopic()).isEqualTo("surprising.linear-perp.book.ticker.v1");
        assertThat(properties.matchTradesTopic())
                .isEqualTo("surprising.linear-perp.match.trades.v1");
        assertThat(properties.isFundingRateExpected()).isTrue();
        assertThat(properties.fundingRateTopic())
                .isEqualTo("surprising.linear-perp.funding.rate.v1");
        assertThat(properties.priceEventsTopic())
                .isEqualTo("surprising.linear-perp.price.events.v1");
        assertThat(properties.getCalculation().getPublishIntervalMs()).isEqualTo(1_000L);
        assertThat(properties.getAudit().getRetention()).isEqualTo(Duration.ofDays(3));
        assertThat(properties.getAudit().getCleanupDelayMs()).isEqualTo(60_000L);
    }

    @Test
    void canResolveMarkTopicsAndGroupFromProductLine() {
        MarkPriceProperties properties = new MarkPriceProperties();
        properties.getKafka().setProductLine(ProductLine.INVERSE_DELIVERY);

        assertThat(properties.getKafka().getGroupId())
                .isEqualTo("surprising-inverse-delivery-mark-price-v1");
        assertThat(properties.bookTickerTopic())
                .isEqualTo("surprising.inverse-delivery.book.ticker.v1");
        assertThat(properties.matchTradesTopic())
                .isEqualTo("surprising.inverse-delivery.match.trades.v1");
        assertThat(properties.isFundingRateExpected()).isFalse();
        assertThat(properties.fundingRateTopic())
                .isEqualTo("surprising.inverse-delivery.funding.rate.v1");
        assertThat(properties.priceEventsTopic())
                .isEqualTo("surprising.inverse-delivery.price.events.v1");
    }

    @Test
    void canResolveFundingTopicForFundingProductLine() {
        MarkPriceProperties properties = new MarkPriceProperties();
        properties.getKafka().setProductLine(ProductLine.INVERSE_PERPETUAL);

        assertThat(properties.isFundingRateExpected()).isTrue();
        assertThat(properties.fundingRateTopic())
                .isEqualTo("surprising.inverse-perp.funding.rate.v1");
    }

    @Test
    void producerUsesDurableIdempotentSettings() {
        var shared =
                new com.surprising.gateway.provider.config.GatewayProductsHealth()
                        .gatewaySharedJsonProducerFactory("kafka-price:9092");
        var delegated = new MarkKafkaConfiguration().markProducerFactory(shared);

        Map<String, Object> config = delegated.getConfigurationProperties();
        assertThat(config)
                .containsEntry(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "kafka-price:9092");
        assertThat(config)
                .containsEntry(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        assertThat(config)
                .containsEntry(
                        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JacksonJsonSerializer.class);
        assertThat(config).containsEntry(ProducerConfig.ACKS_CONFIG, "all");
        assertThat(config).containsEntry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        assertThat(config).containsEntry(ProducerConfig.COMPRESSION_TYPE_CONFIG, "zstd");
        assertThat(config).containsEntry(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
        assertThat(config).containsEntry(JacksonJsonSerializer.ADD_TYPE_INFO_HEADERS, false);
    }

    @Test
    void consumerUsesLiveFeedRecordAckSettings() {
        MarkPriceProperties properties = new MarkPriceProperties();
        properties.getKafka().setBootstrapServers("kafka-price:9092");
        properties.getKafka().setConcurrency(3);
        properties.getKafka().setMaxPollRecords(250);

        MarkKafkaConfiguration configuration = new MarkKafkaConfiguration();
        var consumerFactory =
                (DefaultKafkaConsumerFactory<String, String>)
                        configuration.markConsumerFactory(properties);
        var listenerFactory =
                configuration.kafkaListenerContainerFactory(consumerFactory, properties);

        Map<String, Object> config = consumerFactory.getConfigurationProperties();
        assertThat(config)
                .containsEntry(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, "kafka-price:9092");
        assertThat(config)
                .containsEntry(
                        ConsumerConfig.GROUP_ID_CONFIG, "surprising-linear-perp-mark-price-v1");
        assertThat(config)
                .containsEntry(
                        ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        assertThat(config)
                .containsEntry(
                        ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        assertThat(config).containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        assertThat(config).containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        assertThat(config).containsEntry(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 250);
        assertThat(config)
                .containsEntry(
                        ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG,
                        CooperativeStickyAssignor.class.getName());
        assertThat(ReflectionTestUtils.getField(listenerFactory, "concurrency")).isEqualTo(3);
        assertThat(listenerFactory.getContainerProperties().getAckMode())
                .isEqualTo(ContainerProperties.AckMode.RECORD);
    }

    @Test
    void auditConsumerReadsTheSameTopicFromTheBeginningAndRetriesUntilPersisted() {
        MarkPriceProperties properties = new MarkPriceProperties();
        properties.getKafka().setBootstrapServers("kafka-price:9092");

        MarkKafkaConfiguration configuration = new MarkKafkaConfiguration();
        var consumerFactory =
                (DefaultKafkaConsumerFactory<String, String>)
                        configuration.markAuditConsumerFactory(properties);
        var listenerFactory =
                configuration.markAuditKafkaListenerContainerFactory(consumerFactory, properties);

        assertThat(consumerFactory.getConfigurationProperties())
                .containsEntry(
                        ConsumerConfig.GROUP_ID_CONFIG,
                        "surprising-linear-perp-mark-price-v1-audit-writer")
                .containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                .containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        assertThat(listenerFactory.getContainerProperties().getAckMode())
                .isEqualTo(ContainerProperties.AckMode.BATCH);
        assertThat(ReflectionTestUtils.getField(listenerFactory, "commonErrorHandler"))
                .isInstanceOf(DefaultErrorHandler.class);
    }
}
