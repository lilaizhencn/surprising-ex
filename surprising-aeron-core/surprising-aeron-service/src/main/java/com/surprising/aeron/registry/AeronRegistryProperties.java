package com.surprising.aeron.registry;

import com.surprising.aeron.protocol.CoreGuards;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Aeron 节点向 Nacos 自动注册的配置属性。默认关闭，启用时必须显式提供服务地址。 */
@ConfigurationProperties(prefix = "surprising.aeron.registry")
public record AeronRegistryProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String serverAddr,
        @DefaultValue("surprising-aeron-core") String serviceName,
        @DefaultValue("DEFAULT_GROUP") String group,
        @DefaultValue("DEFAULT") String clusterName,
        @DefaultValue("") String advertisedIp) {
    public AeronRegistryProperties {
        serverAddr = serverAddr == null ? "" : serverAddr.trim();
        serviceName = (CoreGuards.isBlank(serviceName)) ? "surprising-aeron-core" : serviceName.trim();
        group = (CoreGuards.isBlank(group)) ? "DEFAULT_GROUP" : group.trim();
        clusterName = (CoreGuards.isBlank(clusterName)) ? "DEFAULT" : clusterName.trim();
        advertisedIp = advertisedIp == null ? "" : advertisedIp.trim();
    }
}
