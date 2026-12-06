package com.surprising.gateway.provider.config;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.serializer.JacksonJsonSerializer;

public final class KafkaBootstrapServers {
    private static final String LOCAL_DEFAULT = "localhost:9092";

    private KafkaBootstrapServers() {}

    public static String resolve(String override, String fallback) {
        return ConfigValues.nonBlank(override, ConfigValues.nonBlank(fallback, LOCAL_DEFAULT));
    }

    public static Map<String, Object> jsonProducerConfig(String bootstrapServers) {
        return new HashMap<>(
                Map.of(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                        resolve(bootstrapServers, LOCAL_DEFAULT),
                        ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                        StringSerializer.class,
                        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                        JacksonJsonSerializer.class,
                        ProducerConfig.ACKS_CONFIG,
                        "all",
                        ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                        true,
                        ProducerConfig.COMPRESSION_TYPE_CONFIG,
                        "zstd",
                        ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION,
                        5,
                        JacksonJsonSerializer.ADD_TYPE_INFO_HEADERS,
                        false));
    }

    @SuppressWarnings("unchecked")
    public static <K, V> ProducerFactory<K, V> nonDisposableDelegate(
            ProducerFactory<K, V> delegate) {
        return (ProducerFactory<K, V>)
                Proxy.newProxyInstance(
                        ProducerFactory.class.getClassLoader(),
                        new Class<?>[] {ProducerFactory.class},
                        (proxy, method, args) -> method.invoke(delegate, args));
    }
}
