package com.surprising.gateway.config;

import com.surprising.trading.api.utils.Guards;
import com.surprising.aeron.client.topology.AeronClusterTopologyProvider;
import com.surprising.aeron.client.topology.NacosAeronClusterTopologyProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Gateway 在显式开启时才从 Nacos 发现 Aeron 集群拓扑。
 * 属性缺失时不装配该组件；开启后必须提供服务地址，发现失败直接报错，不再回退静态地址。
 */
@Configuration(proxyBeanMethods = false)
public class GatewayAeronTopologyConfiguration {

    @Bean
    @ConditionalOnProperty(name = "surprising.aeron.topology.nacos.enabled", havingValue = "true")
    public AeronClusterTopologyProvider aeronClusterTopologyProvider(
            @Value("${spring.cloud.nacos.discovery.server-addr:${surprising.nacos.server-addr:}}") String nacosAddr) {
        if (Guards.isBlank(nacosAddr)) {
            throw new IllegalStateException(
                    "Nacos server address is required when Aeron topology discovery is enabled");
        }
        return new NacosAeronClusterTopologyProvider(nacosAddr);
    }
}
