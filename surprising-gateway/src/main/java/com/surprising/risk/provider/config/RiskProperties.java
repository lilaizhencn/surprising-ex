package com.surprising.risk.provider.config;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.time.Duration;
import java.util.List;
import lombok.Getter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@ConfigurationProperties(prefix = "surprising.risk")
public class RiskProperties {
    private ProductLine productLine = ProductLine.LINEAR_PERPETUAL;
    private Aeron aeron = new Aeron();

    public void setProductLine(ProductLine value) {
        productLine = value == null ? ProductLine.LINEAR_PERPETUAL : value;
    }

    public void setAeron(Aeron value) {
        aeron = value == null ? new Aeron() : value;
    }

    @Getter
    public static class Aeron {
        private List<String> hostnames = List.of("localhost", "localhost", "localhost");
        private String egressHostname = "localhost";
        private Duration responseTimeout = Duration.ofSeconds(5);
        private int clientConnections = 2;

        public void setHostnames(List<String> value) {
            if (value == null
                    || (value.size() != 1 && value.size() != 3)
                    || value.stream().anyMatch(host -> Guards.isBlank(host))) {
                throw new IllegalArgumentException(
                        "aeron.hostnames must contain one or three nonblank hosts");
            }
            hostnames = List.copyOf(value);
        }

        public void setEgressHostname(String value) {
            Guards.requireNonBlank(value, "aeron.egress-hostname must be nonblank");
            egressHostname = value.trim();
        }

        public void setResponseTimeout(Duration value) {
            Guards.rejectIf(
                    value == null || value.isZero() || value.isNegative(),
                    "aeron.response-timeout must be positive");
            responseTimeout = value;
        }

        public void setClientConnections(int value) {
            Guards.rejectIf(value < 1 || value > 64, "aeron.client-connections must be in [1,64]");
            clientConnections = value;
        }
    }
}
