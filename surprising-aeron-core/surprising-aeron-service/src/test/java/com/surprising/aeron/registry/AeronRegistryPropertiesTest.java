package com.surprising.aeron.registry;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AeronRegistryPropertiesTest {

    @Test
    @DisplayName("未配置时默认关闭注册，且不回落到 127.0.0.1:8848")
    void shouldDisableRegistryByDefaultWithoutLocalAddressFallback() {
        AeronRegistryProperties properties = bind(Map.of());
        assertThat(properties.enabled()).isFalse();
        assertThat(properties.serverAddr()).isEmpty();
    }

    @Test
    @DisplayName("只有显式开启时才启用注册")
    void shouldEnableRegistryOnlyWhenExplicitlyTurnedOn() {
        AeronRegistryProperties properties = bind(Map.of(
                "surprising.aeron.registry.enabled", "true",
                "surprising.aeron.registry.server-addr", "nacos.internal:8848"));
        assertThat(properties.enabled()).isTrue();
        assertThat(properties.serverAddr()).isEqualTo("nacos.internal:8848");
    }

    @Test
    @DisplayName("显式开启但未提供服务地址时应在启动注册时失败")
    void shouldFailWhenEnabledWithoutServerAddress() {
        AeronRegistryProperties properties = bind(Map.of("surprising.aeron.registry.enabled", "true"));
        assertThat(properties.enabled()).isTrue();
        assertThat(properties.serverAddr()).isEmpty();

        AeronNodeRegistrationService service = new AeronNodeRegistrationService(
                new com.surprising.aeron.config.ClusterTopology(
                        com.surprising.product.api.ProductLine.SPOT,
                        0,
                        java.util.List.of("127.0.0.1", "127.0.0.1", "127.0.0.1"),
                        java.nio.file.Path.of("target/test-data/aeron-registry-default")),
                properties);
        assertThatThrownBy(service::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Nacos server address is required");
    }

    private static AeronRegistryProperties bind(Map<String, String> properties) {
        return new Binder(new MapConfigurationPropertySource(properties))
                .bindOrCreate("surprising.aeron.registry", AeronRegistryProperties.class);
    }
}
