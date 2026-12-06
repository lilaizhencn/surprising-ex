package com.surprising.gateway.provider;

import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.websocket.provider.config.WebSocketProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.scheduling.annotation.*;

@SpringBootApplication(
        exclude =
                org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration
                        .class,
        scanBasePackages = {
            "com.surprising.gateway.provider",
            "com.surprising.gateway.c2c",
            "com.surprising.websocket.provider",
            "com.surprising.instrument.provider",
            "com.surprising.asset",
            "com.surprising.affiliate",
            "com.surprising.jpa"
        })
@org.springframework.context.annotation.ComponentScan(
        basePackages = {
            "com.surprising.gateway.provider",
            "com.surprising.gateway.c2c",
            "com.surprising.websocket.provider",
            "com.surprising.instrument.provider",
            "com.surprising.asset",
            "com.surprising.affiliate",
            "com.surprising.jpa"
        })
@EnableConfigurationProperties({
    GatewayProperties.class,
    WebSocketProperties.class,
    com.surprising.gateway.provider.config.GatewayProductsProperties.class,
    com.surprising.instrument.provider.config.InstrumentProperties.class,
    com.surprising.realtime.provider.config.RealtimeRouterProperties.class
})
@org.springframework.context.annotation.Import({
    com.surprising.realtime.provider.RealtimeRouter.class,
    com.surprising.realtime.api.RealtimeJsonPublisher.class,
    com.surprising.gateway.config.GatewayExchangeRateConfiguration.class
})
@EnableKafka
@EnableAsync
@EnableScheduling
public class SurprisingGatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(SurprisingGatewayApplication.class, args);
    }
}
