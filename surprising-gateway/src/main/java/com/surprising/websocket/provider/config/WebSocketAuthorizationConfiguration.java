package com.surprising.websocket.provider.config;

import com.surprising.trading.api.utils.Guards;
import java.util.concurrent.*;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods = false)
public class WebSocketAuthorizationConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    public ThreadPoolExecutor websocketAuthorizationChecks(WebSocketProperties properties) {
        int workers = properties.getSecurity().getAuthorizationWorkers();
        int capacity = properties.getSecurity().getAuthorizationQueueCapacity();
        Guards.rejectIf(
                workers < 1 || workers > 64 || capacity < 1 || capacity > 100_000,
                "invalid websocket authorization capacity");
        var checks =
                new ThreadPoolExecutor(
                        workers,
                        workers,
                        60,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(capacity),
                        Thread.ofVirtual().name("ws-authorization-", 0).factory());
        checks.allowCoreThreadTimeOut(true);
        return checks;
    }
}
