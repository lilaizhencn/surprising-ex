package com.surprising.aeron.config;

import com.surprising.product.api.ProductLine;
import java.nio.file.Path;
import java.util.Arrays;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;

/** 接收 surprising.aeron 下的启动配置，并把它们组装成一个节点可直接使用的配置对象。 */
@Getter
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({CoreRuntimeConfiguration.class, CoreTransportConfiguration.class, RealtimeConfiguration.class})
@ConfigurationProperties(prefix = "surprising.aeron")
public class CoreConfiguration {
    @Setter
    private int matchingEngines = LaneTopology.DEFAULT_MATCHING_ENGINE_COUNT;
    @Setter
    private int accountLanes = LaneTopology.DEFAULT_ACCOUNT_LANE_COUNT;
    @Setter
    private long accountLaneSeed = LaneTopology.DEFAULT_ACCOUNT_LANE_SEED;
    @Setter
    private int matcherWindowSize = LaneTopology.DEFAULT_MATCHER_WINDOW_SIZE;
    @Setter
    private int matchingCompletionCapacity = LaneTopology.DEFAULT_QUEUE_CAPACITY;
    @Setter
    private int accountLaneQueueCapacity = LaneTopology.DEFAULT_QUEUE_CAPACITY;

    @Bean
    public LaneTopology laneTopology() { return createLaneTopology(); }

    private LaneTopology createLaneTopology() {
        return new LaneTopology(matchingEngines, accountLanes, accountLaneSeed, matcherWindowSize,
                matchingCompletionCapacity, accountLaneQueueCapacity);
    }

    public static LaneTopology standaloneLaneTopology() {
        return Binder.get(new StandardEnvironment()).bind("surprising.aeron", Bindable.of(CoreConfiguration.class))
                .orElseGet(CoreConfiguration::new).createLaneTopology();
    }

    private final CpuAffinity cpuAffinity = new CpuAffinity();

    @Setter
    @Getter
    public static final class CpuAffinity {
        private boolean enabled;
        private int ownerCpu = -1;
        private int matcherCpu = -1;
        private int lane0Cpu = -1;
        private int lane1Cpu = -1;
    }

    @Bean
    public TradingCpuAffinity tradingCpuAffinity() {
        return new TradingCpuAffinity(cpuAffinity.enabled, cpuAffinity.ownerCpu,
                cpuAffinity.matcherCpu, cpuAffinity.lane0Cpu, cpuAffinity.lane1Cpu);
    }

    private String productLine;
    @Setter
    private int nodeId;
    private String hostnames = "localhost,localhost,localhost";
    private Path dataDir = Path.of("data/aeron");

    public void setProductLine(String productLine) {
        this.productLine = productLine == null ? null : productLine.trim();
    }

    public void setHostnames(String hostnames) {
        if (hostnames != null && !hostnames.isBlank()) this.hostnames = hostnames.trim();
    }

    public void setDataDir(Path dataDir) {
        if (dataDir != null) this.dataDir = dataDir;
    }

    @Bean
    public ClusterTopology clusterTopology() {
        if (productLine == null || productLine.isBlank()) {
            throw new IllegalStateException("surprising.aeron.product-line is required");
        }
        return new ClusterTopology(ProductLine.requireExternalCode(productLine), nodeId,
                Arrays.stream(hostnames.split(",")).map(String::trim).toList(), dataDir);
    }
}
