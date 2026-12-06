package com.surprising.aeron.config;

import com.surprising.aeron.protocol.*;
import com.surprising.product.api.ProductLine;
import io.aeron.*;
import java.nio.file.Path;
import java.util.*;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 保存一个产品线节点的成员编号、地址和数据目录，并统一计算它要使用的端口与通道。同一套规则也供客户端和运维工具使用，避免服务端与客户端各自拼出不同的地址。 */
@Accessors(fluent = true, chain = false)
public final class ClusterTopology {
    private static final int TERM_LENGTH = 64 * 1024;
    @Getter private final ProductLine productLine;
    @Getter private final int nodeId;
    private final List<String> hostnames;
    private final Path dataDirectory;

    public ClusterTopology(
            ProductLine productLine, int nodeId, List<String> hostnames, Path dataDirectory) {
        this.productLine = Objects.requireNonNull(productLine, "productLine");
        ProductLineClusterLayout.requireHostnames(hostnames);
        CoreGuards.rejectIf(
                nodeId < 0 || nodeId >= hostnames.size(),
                "nodeId must identify a configured cluster member");
        this.nodeId = nodeId;
        this.hostnames = List.copyOf(hostnames);
        this.dataDirectory = Objects.requireNonNull(dataDirectory, "dataDirectory");
    }

    public static ClusterTopology fromSystemProperties() {
        ProductLine productLine =
                ProductLine.requireExternalCode(
                        System.getProperty("surprising.aeron.product-line", "SPOT"));
        int nodeId = Integer.parseInt(System.getProperty("surprising.aeron.node-id", "0"));
        List<String> hostnames =
                Arrays.stream(
                                System.getProperty(
                                                "surprising.aeron.hostnames",
                                                "localhost,localhost,localhost")
                                        .split(","))
                        .map(String::trim)
                        .toList();
        Path dataDirectory = Path.of(System.getProperty("surprising.aeron.data-dir", "data/aeron"));
        return new ClusterTopology(productLine, nodeId, hostnames, dataDirectory);
    }

    public int clusterId() {
        return ProductLineClusterLayout.clusterId(productLine);
    }

    public String hostname() {
        return hostnames.get(nodeId);
    }

    public Path nodeDirectory() {
        return dataDirectory.resolve(productLine.name().toLowerCase()).resolve("node" + nodeId);
    }

    public String aeronDirectoryName() {
        return CommonContext.getAeronDirectoryName()
                + "-surprising-"
                + productLine.name().toLowerCase()
                + "-"
                + nodeId;
    }

    public String archiveControlChannel() {
        return udpChannel(nodeId, hostname(), ProductLineClusterLayout.ARCHIVE_CONTROL_OFFSET);
    }

    public String clusterMembers() {
        return ProductLineClusterLayout.clusterMembers(productLine, hostnames);
    }

    public String ingressEndpoints() {
        return ProductLineClusterLayout.ingressEndpoints(productLine, hostnames);
    }

    public String replicationChannel() {
        return new ChannelUriStringBuilder().media("udp").endpoint(hostname() + ":0").build();
    }

    private String udpChannel(int memberId, String host, int offset) {
        return new ChannelUriStringBuilder()
                .media("udp")
                .termLength(TERM_LENGTH)
                .endpoint(host + ":" + ProductLineClusterLayout.port(productLine, memberId, offset))
                .build();
    }
}
