package com.surprising.gateway.provider.config;

import com.surprising.trading.api.utils.Guards;
import java.time.Duration;
import java.util.List;
import lombok.Getter;

/** 各业务独立持有连接参数，连接数约束由具体业务定义。 */
@Getter
public abstract class AeronConnectionProperties {
    private List<String> hostnames = List.of("localhost", "localhost", "localhost");
    private String egressHostname = "localhost";
    private Duration responseTimeout = Duration.ofSeconds(5);

    public void setHostnames(List<String> hostnames) {
        if (hostnames == null
                || (hostnames.size() != 1 && hostnames.size() != 3)
                || hostnames.stream().anyMatch(value -> Guards.isBlank(value))) {
            throw new IllegalArgumentException(
                    "aeron hostnames must contain one or three non-blank members");
        }
        this.hostnames = List.copyOf(hostnames);
    }

    public void setEgressHostname(String egressHostname) {
        Guards.requireNonBlank(egressHostname, "aeron egress hostname is required");
        this.egressHostname = egressHostname.trim();
    }

    public void setResponseTimeout(Duration responseTimeout) {
        Guards.rejectIf(
                responseTimeout == null || responseTimeout.isZero() || responseTimeout.isNegative(),
                "aeron response timeout must be positive");
        this.responseTimeout = responseTimeout;
    }
}
