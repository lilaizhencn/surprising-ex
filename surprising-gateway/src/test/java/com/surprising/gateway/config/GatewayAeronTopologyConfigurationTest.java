package com.surprising.gateway.config;

import java.lang.reflect.Method;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayAeronTopologyConfigurationTest {

    @Test
    @DisplayName("未配置 surprising.aeron.topology.nacos.enabled 时不装配 Nacos 拓扑")
    void shouldKeepNacosTopologyDisabledWhenPropertyIsMissing() throws Exception {
        Method method = GatewayAeronTopologyConfiguration.class.getMethod(
                "aeronClusterTopologyProvider", String.class);
        ConditionalOnProperty condition = method.getAnnotation(ConditionalOnProperty.class);
        assertThat(condition).isNotNull();
        assertThat(condition.name()).containsExactly("surprising.aeron.topology.nacos.enabled");
        assertThat(condition.havingValue()).isEqualTo("true");
        assertThat(condition.matchIfMissing()).isFalse();
    }

    @Test
    @DisplayName("显式开启但未提供服务地址时应失败，不默认连 127.0.0.1:8848")
    void shouldRequireServerAddressWhenNacosTopologyIsEnabled() {
        GatewayAeronTopologyConfiguration configuration = new GatewayAeronTopologyConfiguration();
        assertThatThrownBy(() -> configuration.aeronClusterTopologyProvider(" "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Nacos server address is required");
    }
}
