package com.surprising.websocket.provider.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "surprising.websocket")
public class WebSocketProperties {
    private Session session = new Session();
    private Security security = new Security();
    private Fanout fanout = new Fanout();
    private Netty netty = new Netty();

    @Getter
    @Setter
    public static class Session {
        private int maxSubscriptions = 200;
        private int outboundQueueCapacity = 1000;
        private Duration sendTimeout = Duration.ofSeconds(5);
    }

    @Getter
    @Setter
    public static class Security {
        private int authorizationWorkers = 4;
        private int authorizationQueueCapacity = 256;
        private List<String> allowedOrigins = new ArrayList<>(List.of("*"));
    }

    @Getter
    @Setter
    public static class Fanout {
        private Duration candlePartialCoalesceWindow = Duration.ofMillis(250);
        private Duration depthCoalesceWindow = Duration.ofMillis(50);
        private Duration markPriceMaxAge = Duration.ofSeconds(3);
        private Duration markPriceAllowedFutureSkew = Duration.ofSeconds(1);
    }

    @Getter
    @Setter
    public static class Netty {
        private boolean enabled = true;
        private int port = 8081;
        private int bossThreads = 1;
        private int workerThreads = 0;
        private int maxFramePayloadLength = 65536;
        private int writeBufferLowWaterMark = 32768;
        private int writeBufferHighWaterMark = 65536;
        private Duration idleTimeout = Duration.ofSeconds(60);
    }
}
