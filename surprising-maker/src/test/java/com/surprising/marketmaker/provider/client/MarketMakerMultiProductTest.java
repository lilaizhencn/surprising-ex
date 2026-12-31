package com.surprising.marketmaker.provider.client;

import static org.assertj.core.api.Assertions.*;

import com.surprising.marketmaker.provider.config.MarketMakerBusinessSettings;
import com.surprising.marketmaker.provider.config.MarketMakerConfiguration;
import com.surprising.marketmaker.provider.config.MarketMakerInfrastructureProperties;
import com.surprising.marketmaker.provider.service.MarketMakerBusinessSettingsService;
import com.surprising.marketmaker.provider.store.MarketMakerBusinessSettingsStore;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.json.JsonMapper;

class MarketMakerMultiProductTest {
    @Test
    void singleNodeSupportsAllSixProductLinesWithIsolatedBusinessSettings() {
        var infra = new MarketMakerInfrastructureProperties();
        infra.setProductLines(List.of(ProductLine.values()));
        infra.setNodeId("multi-node-1");

        assertThat(infra.isProductLineConfigured()).isTrue();
        assertThat(infra.primaryProductLine()).isEqualTo(ProductLine.SPOT);
        assertThat(infra.resolvedProductLines()).containsExactly(ProductLine.values());

        var properties = new com.surprising.marketmaker.provider.config.MarketMakerProperties();
        properties.setProductLine(infra.primaryProductLine());
        properties.setProductLines(infra.resolvedProductLines());
        properties.getEngine().setNodeId(infra.getNodeId());
        assertThat(properties.configuredProductLines()).containsExactly(ProductLine.values());

        var json = JsonMapper.builder().findAndAddModules().build();
        var store = new MarketMakerBusinessSettingsStore(properties, json);
        var service = new MarketMakerBusinessSettingsService(properties, store);

        var spotUpdate = MarketMakerBusinessSettings.initialDisabled();
        spotUpdate.quoting().setOrderLevels(12);
        var savedSpot = service.save(ProductLine.SPOT, spotUpdate, 1, "admin", "spot tuning");

        assertThat(savedSpot.version()).isEqualTo(2);
        assertThat(service.current(ProductLine.SPOT).settings().quoting().getOrderLevels())
                .isEqualTo(12);
        assertThat(service.current(ProductLine.LINEAR_PERPETUAL).version()).isEqualTo(1);
        assertThat(service.current(ProductLine.OPTION).version()).isEqualTo(1);
    }

    @Test
    void aeronGatewayResolvesPerProductLineClusterHostsWithGlobalFallback() {
        var env = new StandardEnvironment();
        env.getPropertySources()
                .addFirst(
                        new MapPropertySource(
                                "multi-host",
                                Map.of(
                                        "surprising.market-maker.aeron.enabled",
                                        "false",
                                        "AERON_CLUSTER_HOSTNAMES",
                                        "10.2.0.8",
                                        "AERON_EGRESS_HOSTNAME",
                                        "10.2.0.5",
                                        "surprising.market-maker.aeron.products.spot.hostnames",
                                        "10.2.0.9,10.2.0.10",
                                        "surprising.market-maker.aeron.products.spot.egress-hostname",
                                        "10.2.0.5",
                                        "AERON_CLUSTER_HOSTNAMES_OPTION",
                                        "10.2.0.11")));
        var gateway = new MakerAeronTradingGateway(env, null);

        assertThat(gateway.resolveHostnames(ProductLine.LINEAR_PERPETUAL))
                .containsExactly("10.2.0.8");
        assertThat(gateway.resolveHostnames(ProductLine.SPOT))
                .containsExactly("10.2.0.9", "10.2.0.10");
        assertThat(gateway.resolveHostnames(ProductLine.OPTION)).containsExactly("10.2.0.11");
        assertThat(gateway.resolveEgressHostname(ProductLine.LINEAR_PERPETUAL))
                .isEqualTo("10.2.0.5");
        assertThat(gateway.resolveEgressHostname(ProductLine.SPOT)).isEqualTo("10.2.0.5");
    }
}
