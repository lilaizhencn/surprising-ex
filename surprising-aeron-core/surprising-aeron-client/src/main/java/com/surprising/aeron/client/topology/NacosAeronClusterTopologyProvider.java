package com.surprising.aeron.client.topology;

import com.alibaba.nacos.api.PropertyKeyConst;
import com.alibaba.nacos.api.naming.NamingFactory;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.surprising.aeron.protocol.ProductLineClusterLayout;
import com.surprising.product.api.ProductLine;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 基于 Nacos 服务发现的 Aeron 集群拓扑提供者。
 * 从 Nacos 发现指定产品线的集群成员，提取主机地址并按 nodeId 排序；
 * 未发现、实例数不符合或查询异常时直接失败，不回退静态配置或上次成功结果。
 */
public class NacosAeronClusterTopologyProvider implements AeronClusterTopologyProvider, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NacosAeronClusterTopologyProvider.class);

    private final NamingService namingService;
    private final boolean ownsNamingService;
    private final String serviceName;
    private final String group;

    public NacosAeronClusterTopologyProvider(String serverAddr) {
        this(serverAddr, "surprising-aeron-core", "DEFAULT_GROUP");
    }

    public NacosAeronClusterTopologyProvider(String serverAddr, String serviceName, String group) {
        this(createNamingService(serverAddr), true, serviceName, group);
    }

    public NacosAeronClusterTopologyProvider(NamingService namingService) {
        this(namingService, false, "surprising-aeron-core", "DEFAULT_GROUP");
    }

    NacosAeronClusterTopologyProvider(
            NamingService namingService,
            boolean ownsNamingService,
            String serviceName,
            String group) {
        this.namingService = Objects.requireNonNull(namingService, "namingService");
        this.ownsNamingService = ownsNamingService;
        this.serviceName = (serviceName == null || serviceName.isBlank()) ? "surprising-aeron-core" : serviceName.trim();
        this.group = (group == null || group.isBlank()) ? "DEFAULT_GROUP" : group.trim();
    }

    private static NamingService createNamingService(String serverAddr) {
        if (serverAddr == null || serverAddr.isBlank()) {
            throw new IllegalStateException("Nacos server address is required for Aeron topology discovery");
        }
        try {
            Properties properties = new Properties();
            properties.put(PropertyKeyConst.SERVER_ADDR, serverAddr.trim());
            return NamingFactory.createNamingService(properties);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to create Nacos NamingService for Aeron topology: " + e.getMessage(), e);
        }
    }

    @Override
    public List<String> lookupHostnames(ProductLine productLine) {
        Objects.requireNonNull(productLine, "productLine");
        List<Instance> instances;
        try {
            instances = namingService.selectInstances(serviceName, group, true);
        } catch (RuntimeException e) {
            throw new IllegalStateException(failureMessage(productLine), e);
        } catch (Exception e) {
            throw new IllegalStateException(failureMessage(productLine), e);
        }
        if (instances == null || instances.isEmpty()) {
            throw new IllegalStateException(failureMessage(productLine) + ": Nacos returned no instances");
        }
        List<Instance> matched = instances.stream()
                .filter(inst -> {
                    Map<String, String> meta = inst.getMetadata();
                    return meta != null && productLine.name().equalsIgnoreCase(meta.get("productLine"));
                })
                .sorted(Comparator.comparingInt(this::extractNodeId))
                .toList();
        if (matched.size() != 1 && matched.size() != ProductLineClusterLayout.MEMBER_COUNT) {
            throw new IllegalStateException(failureMessage(productLine)
                    + ": Nacos returned unexpected instance count (" + matched.size() + "), required 1 or "
                    + ProductLineClusterLayout.MEMBER_COUNT);
        }
        List<String> hostnames = matched.stream().map(Instance::getIp).toList();
        log.debug("Resolved Aeron cluster hostnames from Nacos productLine={} hostnames={}", productLine, hostnames);
        return hostnames;
    }

    private String failureMessage(ProductLine productLine) {
        return "Failed to resolve Aeron cluster topology from Nacos for productLine="
                + productLine + " (serviceName=" + serviceName + ", group=" + group + ")";
    }

    private int extractNodeId(Instance instance) {
        if (instance.getMetadata() != null) {
            String nodeIdStr = instance.getMetadata().get("nodeId");
            if (nodeIdStr != null) {
                try {
                    return Integer.parseInt(nodeIdStr.trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return 0;
    }

    @Override
    public void close() {
        if (ownsNamingService && namingService != null) {
            try {
                namingService.shutDown();
            } catch (Exception ignored) {
            }
        }
    }
}
