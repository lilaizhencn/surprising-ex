package com.surprising.aeron.config;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.product.api.ProductLine;
import java.nio.file.Path;
import java.util.Arrays;
import lombok.Getter;
import lombok.Setter;

/** 接收 surprising.aeron 下的启动配置，并把它们组装成一个节点可直接使用的配置对象。 */
@Getter
public class CoreConfiguration {
    @Setter private int matcherWindowSize = CoreCapacities.DEFAULT_MATCHER_WINDOW_SIZE;
    @Setter private int matchingCompletionCapacity = CoreCapacities.DEFAULT_QUEUE_CAPACITY;
    @Setter private int accountLaneQueueCapacity = CoreCapacities.DEFAULT_QUEUE_CAPACITY;

    public CoreCapacities coreCapacities() {
        return new CoreCapacities(
                matcherWindowSize, matchingCompletionCapacity, accountLaneQueueCapacity);
    }

    public static CoreCapacities standaloneCapacities() {
        return CoreConfigLoader.fromSystemProperties().coreConfiguration().coreCapacities();
    }

    private String productLine;
    @Setter private int nodeId;
    private String hostnames = "localhost,localhost,localhost";
    private Path dataDir = Path.of("data/aeron");

    public void setProductLine(String productLine) {
        this.productLine = productLine == null ? null : productLine.trim();
    }

    public void setHostnames(String hostnames) {
        if (CoreGuards.hasText(hostnames)) this.hostnames = hostnames.trim();
    }

    public void setDataDir(Path dataDir) {
        if (dataDir != null) this.dataDir = dataDir;
    }

    public ClusterTopology clusterTopology() {
        if (CoreGuards.isBlank(productLine))
            throw new IllegalStateException("surprising.aeron.product-line is required");
        return new ClusterTopology(
                ProductLine.requireExternalCode(productLine),
                nodeId,
                Arrays.stream(hostnames.split(",")).map(String::trim).toList(),
                dataDir);
    }
}
