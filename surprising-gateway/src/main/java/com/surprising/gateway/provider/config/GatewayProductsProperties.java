package com.surprising.gateway.provider.config;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.time.Duration;
import java.util.*;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Core 连接部署参数；产品线启用状态只从数据库读取。 */
@Getter
@ConfigurationProperties("surprising.gateway.products")
public class GatewayProductsProperties {
    @Setter private Core defaultCore;
    private Map<ProductLine, Core> cores = new EnumMap<>(ProductLine.class);

    public void setCores(Map<ProductLine, Core> cores) {
        this.cores = new EnumMap<>(ProductLine.class);
        if (cores != null) this.cores.putAll(cores);
    }

    public Core coreFor(ProductLine product) {
        Core core = cores.get(product);
        return core != null ? core : defaultCore;
    }

    public void validate(ProductLine product) {
        Core core = coreFor(product);
        Guards.requireNonNull(core, "missing Gateway Core connection: " + product);
        core.validate();
    }

    @Getter
    @Setter
    public static class Core {
        private List<String> hostnames = List.of("localhost");
        private String egressHostname = "localhost";
        private Duration responseTimeout = Duration.ofSeconds(5);
        private int clientConnections = 4;

        public void setHostnames(List<String> hostnames) {
            this.hostnames = hostnames == null ? List.of() : List.copyOf(hostnames);
        }

        void validate() {
            if ((hostnames.size() != 1 && hostnames.size() != 3)
                    || hostnames.stream().anyMatch(String::isBlank)
                    || Guards.isBlank(egressHostname)
                    || responseTimeout == null
                    || responseTimeout.compareTo(Duration.ofMillis(1)) < 0
                    || responseTimeout.compareTo(Duration.ofMinutes(1)) > 0
                    || clientConnections < 1
                    || clientConnections > 64)
                throw new IllegalArgumentException("invalid Gateway Core connection configuration");
        }
    }
}
