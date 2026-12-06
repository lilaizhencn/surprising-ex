package com.surprising.gateway.provider.config;

public final class KafkaBootstrapServers {
    private static final String LOCAL_DEFAULT = "localhost:9092";

    private KafkaBootstrapServers() {}

    public static String resolve(String override, String fallback) {
        return ConfigValues.nonBlank(override, ConfigValues.nonBlank(fallback, LOCAL_DEFAULT));
    }
}
