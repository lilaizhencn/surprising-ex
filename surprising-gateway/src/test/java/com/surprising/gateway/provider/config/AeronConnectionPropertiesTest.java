package com.surprising.gateway.provider.config;

import static org.assertj.core.api.Assertions.*;

import com.surprising.account.provider.config.AccountProperties;
import com.surprising.price.mark.config.MarkPriceProperties;
import com.surprising.trading.order.config.TradingOrderProperties;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class AeronConnectionPropertiesTest {
    @Test
    void nestedBindingsKeepIndependentDefaultsAndLimits() {
        var binder =
                new Binder(
                        new MapConfigurationPropertySource(
                                Map.of(
                                        "account.aeron.hostnames",
                                        "a,b,c",
                                        "account.aeron.source-identity",
                                        " source ",
                                        "order.aeron.egress-hostname",
                                        " node ",
                                        "order.aeron.node-id",
                                        "7",
                                        "price.aeron.response-timeout",
                                        "2s")));
        var account = binder.bind("account", AccountProperties.class).get().getAeron();
        var order = binder.bind("order", TradingOrderProperties.class).get().getAeron();
        var price = binder.bind("price", MarkPriceProperties.class).get().getAeron();
        assertThat(account.getHostnames()).containsExactly("a", "b", "c");
        assertThat(account.getSourceIdentity()).isEqualTo("source");
        assertThat(order.getEgressHostname()).isEqualTo("node");
        assertThat(order.getNodeId()).isEqualTo(7);
        assertThat(price.getResponseTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(order.getResponseTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(account.getClientConnections()).isEqualTo(4);
        assertThat(order.getClientConnections()).isEqualTo(4);
        assertThat(price.getClientConnections()).isOne();
        assertThatIllegalArgumentException().isThrownBy(() -> price.setClientConnections(2));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> account.setHostnames(List.of("a", "b")));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> order.setResponseTimeout(Duration.ZERO));
    }
}
