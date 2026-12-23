package com.surprising.gateway.provider.config;

import com.surprising.account.provider.service.AccountAeronGateway;
import com.surprising.aeron.client.SurprisingAeronClient;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.service.GatewayProductSettings;
import com.surprising.trading.order.service.MarkPriceReadinessHealthIndicator;
import io.aeron.driver.MediaDriver;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.contributor.*;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
public class GatewayProductsHealth {
    private volatile MediaDriver ownedFallbackDriver;
    @Bean("taskScheduler")
    ThreadPoolTaskScheduler gatewayScheduler() {
        return scheduler(4, "gateway-shared-scheduled-", true);
    }

    @Bean("gatewayProductActivationScheduler")
    ThreadPoolTaskScheduler activationScheduler() {
        return scheduler(1, "gateway-product-activation-", false);
    }

    private static ThreadPoolTaskScheduler scheduler(
            int poolSize, String prefix, boolean removeOnCancel) {
        var s = new ThreadPoolTaskScheduler();
        s.setPoolSize(poolSize);
        s.setThreadNamePrefix(prefix);
        s.setRemoveOnCancelPolicy(removeOnCancel);
        s.setAwaitTerminationSeconds(5);
        return s;
    }

    /** 优先复用 Gateway 已启动的 appMediaDriver，避免同进程额外拉起一套 MediaDriver 占用共享内存与线程。 */
    @Bean(name = "productCommandMediaDriver", destroyMethod = "")
    public MediaDriver productCommandMediaDriver(
            @Autowired(required = false) @Qualifier("appMediaDriver") MediaDriver appMediaDriver) {
        if (appMediaDriver != null) {
            return appMediaDriver;
        }
        String dir =
                Path.of(
                                System.getProperty("java.io.tmpdir"),
                                "surprising-gateway-command-"
                                        + ProcessHandle.current().pid()
                                        + "-"
                                        + UUID.randomUUID())
                        .toString();
        MediaDriver fallback = SurprisingAeronClient.newMediaDriver(dir);
        this.ownedFallbackDriver = fallback;
        return fallback;
    }

    @PreDestroy
    void closeFallbackDriver() {
        MediaDriver driver = ownedFallbackDriver;
        ownedFallbackDriver = null;
        if (driver != null) {
            driver.close();
        }
    }

    @Bean("markPriceReadiness")
    HealthIndicator prices(GatewayProductServices products) {
        return () -> {
            var details = new LinkedHashMap<String, Object>();
            boolean ready = true;
            for (var product : products.enabled()) {
                var health =
                        products.service(product, MarkPriceReadinessHealthIndicator.class).health();
                details.put(product.name(), health);
                ready &= "UP".equals(health.getStatus().getCode());
            }
            return (ready ? Health.up() : Health.outOfService()).withDetails(details).build();
        };
    }

    @Bean("gatewayProducts")
    HealthIndicator cores(GatewayProductServices products, GatewayProductSettings settings) {
        return () -> {
            var details = new LinkedHashMap<String, Object>();
            boolean ready = true;
            for (var desired : settings.list()) {
                if (!desired.enabled()) continue;
                var product = desired.productLine();
                if (!products.enabled().contains(product)) {
                    details.put(
                            product.name(),
                            products.errors().getOrDefault(product, "INITIALIZING"));
                    ready = false;
                    continue;
                }
                try {
                    var res =
                            products.service(product, AccountAeronGateway.class)
                                    .query(
                                            CoreMessageType.LANE_METRICS_QUERY,
                                            UUID.randomUUID(),
                                            new byte[0]);
                    boolean up = res.status() == ResponseStatus.OK;
                    details.put(product.name(), up ? "UP" : res.resultCode().name());
                    ready &= up;
                } catch (RuntimeException ex) {
                    details.put(product.name(), "UNAVAILABLE");
                    ready = false;
                }
            }
            return (ready ? Health.up() : Health.outOfService()).withDetails(details).build();
        };
    }
}
