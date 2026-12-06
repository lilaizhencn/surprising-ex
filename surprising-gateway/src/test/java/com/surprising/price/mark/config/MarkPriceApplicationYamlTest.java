package com.surprising.price.mark.config;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

class MarkPriceApplicationYamlTest {

    @Test
    void singleNodeClusterAddressBindsToMarkPriceCorePublisher() throws IOException {
        StandardEnvironment environment =
                environment(
                        Map.of(
                                "PRODUCT_LINE", "LINEAR_PERPETUAL",
                                "surprising.gateway.products.default-core.hostnames", "127.0.0.1",
                                "surprising.gateway.products.default-core.egress-hostname",
                                        "127.0.0.1"));
        var gatewayProducts =
                Binder.get(environment)
                        .bind(
                                "surprising.gateway.products",
                                Bindable.of(
                                        com.surprising.gateway.provider.config
                                                .GatewayProductsProperties.class))
                        .get();
        assertThat(
                        gatewayProducts
                                .coreFor(com.surprising.product.api.ProductLine.LINEAR_PERPETUAL)
                                .getHostnames())
                .containsExactly("127.0.0.1");
        assertThat(
                        gatewayProducts
                                .coreFor(com.surprising.product.api.ProductLine.LINEAR_PERPETUAL)
                                .getEgressHostname())
                .isEqualTo("127.0.0.1");
    }

    @ParameterizedTest
    @ValueSource(longs = {1000L, 500L, 250L, 100L})
    void environmentCannotOverrideBusinessPublishInterval(long publishIntervalMs)
            throws IOException {
        MarkPriceProperties properties = bind(publishIntervalMs);

        assertThat(properties.getCalculation().getPublishIntervalMs()).isEqualTo(1000L);
        assertThat(Validation.buildDefaultValidatorFactory().getValidator().validate(properties))
                .isEmpty();
    }

    private MarkPriceProperties bind(long publishIntervalMs) throws IOException {
        return bind(
                environment(
                        Map.of(
                                "PRODUCT_LINE",
                                "LINEAR_PERPETUAL",
                                "MARK_PUBLISH_INTERVAL_MS",
                                Long.toString(publishIntervalMs))));
    }

    private StandardEnvironment environment(Map<String, Object> overrides) throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("matrix", overrides));
        List<PropertySource<?>> sources =
                new YamlPropertySourceLoader()
                        .load("application", new ClassPathResource("application.yml"));
        sources.forEach(environment.getPropertySources()::addLast);
        return environment;
    }

    private MarkPriceProperties bind(StandardEnvironment environment) {
        return new com.surprising.price.settings.config.PriceInfrastructureConfiguration()
                .markPriceProperties(environment);
    }
}
