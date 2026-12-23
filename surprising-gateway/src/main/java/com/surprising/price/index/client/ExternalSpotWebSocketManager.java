package com.surprising.price.index.client;

import com.surprising.price.index.config.IndexPriceProperties;
import com.surprising.price.index.model.SourceQuote;
import com.surprising.price.index.service.*;
import com.surprising.trading.api.utils.Guards;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.*;
import org.springframework.context.event.*;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class ExternalSpotWebSocketManager {
    private final IndexPriceProperties properties;
    private final java.util.Set<IndexInstrumentConfigService> configServices =
            ConcurrentHashMap.newKeySet();
    private final ExternalSpotPriceClient externalSpotPriceClient;
    private final LatestSourceQuoteStore latestSourceQuoteStore;
    private final TaskScheduler taskScheduler;
    private volatile HttpClient httpClient;
    private final AtomicReference<ScheduledFuture<?>> healthCheckFuture = new AtomicReference<>();
    private final Map<String, WsSession> sessions = new ConcurrentHashMap<>();
    private volatile boolean running;

    public ExternalSpotWebSocketManager(
            IndexPriceProperties properties,
            IndexInstrumentConfigService indexInstrumentConfigService,
            ExternalSpotPriceClient externalSpotPriceClient,
            LatestSourceQuoteStore latestSourceQuoteStore) {
        this(
                properties,
                indexInstrumentConfigService,
                externalSpotPriceClient,
                latestSourceQuoteStore,
                null);
    }

    @Autowired
    public ExternalSpotWebSocketManager(
            IndexPriceProperties properties,
            IndexInstrumentConfigService indexInstrumentConfigService,
            ExternalSpotPriceClient externalSpotPriceClient,
            LatestSourceQuoteStore latestSourceQuoteStore,
            @Qualifier("taskScheduler") TaskScheduler taskScheduler) {
        this.properties = properties;
        if (indexInstrumentConfigService != null) {
            this.configServices.add(indexInstrumentConfigService);
        }
        this.externalSpotPriceClient = externalSpotPriceClient;
        this.latestSourceQuoteStore = latestSourceQuoteStore;
        this.taskScheduler = taskScheduler;
    }

    public ExternalSpotWebSocketManager(
            IndexPriceProperties properties,
            ExternalSpotPriceClient externalSpotPriceClient,
            LatestSourceQuoteStore latestSourceQuoteStore,
            TaskScheduler taskScheduler) {
        this(properties, null, externalSpotPriceClient, latestSourceQuoteStore, taskScheduler);
    }

    public void registerConfigService(IndexInstrumentConfigService service) {
        if (service != null) {
            configServices.add(service);
        }
    }

    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener(ContextRefreshedEvent.class)
    public void start() {
        running = true;
        if (!refreshAndSchedule()) {
            log.info("No external spot WebSocket sources configured");
        }
    }

    private void ensureHealthCheckScheduled() {
        if (taskScheduler == null || healthCheckFuture.get() != null) return;
        long intervalMs =
                Math.max(1000L, properties.getWebSocket().getHealthCheckInterval().toMillis());
        ScheduledFuture<?> scheduled =
                taskScheduler.scheduleAtFixedRate(
                        this::checkIdleSessions, Duration.ofMillis(intervalMs));
        if (!healthCheckFuture.compareAndSet(null, scheduled)) {
            scheduled.cancel(false);
        }
    }

    public void refreshConnections() {
        if (!running) return;
        refreshAndSchedule();
    }

    private boolean refreshAndSchedule() {
        Map<String, List<TrackedSource>> grouped =
                properties.getWebSocket().isEnabled() ? groupedSources() : Map.of();
        refreshConnections(grouped);
        if (!grouped.isEmpty()) {
            ensureHealthCheckScheduled();
            return true;
        }
        return false;
    }

    public List<WebSocketHealth> health() {
        long now = System.currentTimeMillis();
        return sessions.values().stream()
                .map(session ->
                        new WebSocketHealth(
                                session.url,
                                session.sources().size(),
                                session.webSocket.get() != null,
                                Math.max(0L, now - session.lastFrameEpochMillis.get()),
                                session.reconnectAttempts.get(),
                                session.sources().stream()
                                        .map(source ->
                                                new WebSocketSourceHealth(
                                                        source.instrumentId(),
                                                        source.source().getName(),
                                                        "PUBLIC_WEBSOCKET"))
                                        .toList()))
                .toList();
    }

    @PreDestroy
    public void stop() {
        running = false;
        ScheduledFuture<?> future = healthCheckFuture.getAndSet(null);
        if (future != null) future.cancel(false);
        sessions.values()
                .forEach(session -> {
                    session.listener = null;
                    WebSocket webSocket = session.webSocket.getAndSet(null);
                    if (webSocket != null) webSocket.abort();
                });
        sessions.clear();
        HttpClient client = httpClient;
        if (client != null) client.shutdownNow();
    }

    private HttpClient httpClient() {
        HttpClient client = httpClient;
        if (client != null) return client;
        synchronized (this) {
            if (httpClient == null) {
                httpClient =
                        HttpClient.newBuilder()
                                .connectTimeout(properties.getHttp().getConnectTimeout())
                                .proxy(properties.getHttp().proxySelector())
                                .build();
            }
            return httpClient;
        }
    }

    private Map<String, List<TrackedSource>> groupedSources() {
        Map<String, List<TrackedSource>> grouped = new LinkedHashMap<>();
        for (IndexInstrumentConfigService configService : configServices) {
            for (IndexPriceProperties.SymbolConfig instrumentId : configService.symbols()) {
                for (IndexPriceProperties.SourceConfig source : instrumentId.getSources()) {
                    if (source.isEnabled()
                            && source.isWebsocketEnabled()
                            && hasText(source.getWebsocketUrl())) {
                        grouped.computeIfAbsent(
                                        source.getWebsocketUrl(), ignored -> new ArrayList<>())
                                .add(new TrackedSource(instrumentId.getInstrumentId(), source));
                    }
                }
            }
        }
        return grouped;
    }

    private void refreshConnections(Map<String, List<TrackedSource>> grouped) {
        sessions.forEach((url, session) -> {
            if (!grouped.containsKey(url) && sessions.remove(url, session)) {
                WebSocket webSocket = session.webSocket.getAndSet(null);
                if (webSocket != null) {
                    webSocket.abort();
                }
            }
        });
        grouped.forEach((url, sources) -> {
            WsSession session =
                    sessions.computeIfAbsent(url, ignored -> new WsSession(url, sources));
            session.updateSources(sources);
            var desiredMessages = new java.util.HashSet<String>();
            for (var source : sources) {
                String message = source.source().getWebsocketSubscribeMessage();
                if (hasText(message)) desiredMessages.add(message);
            }
            if (session.sentSubscribeMessages.stream()
                    .anyMatch(message -> !desiredMessages.contains(message))) {
                // Reconnect with only current subscriptions; retired symbols must stop upstream
                // work.
                scheduleReconnect(session, "subscriptions removed or changed");
                return;
            }
            WebSocket webSocket = session.webSocket.get();
            if (webSocket == null) {
                if (!session.reconnectScheduled.get()) {
                    connect(session);
                }
            } else {
                subscribeNewSources(webSocket, session);
            }
        });
    }

    private void connect(WsSession session) {
        synchronized (session) {
            if (!running
                    || !properties.getWebSocket().isEnabled()
                    || sessions.get(session.url) != session
                    || session.webSocket.get() != null
                    || session.reconnectScheduled.get()
                    || !session.connecting.compareAndSet(false, true)) return;
            SourceWebSocketListener listener = new SourceWebSocketListener(session);
            session.listener = listener;
            httpClient()
                    .newWebSocketBuilder()
                    .connectTimeout(properties.getHttp().getConnectTimeout())
                    .buildAsync(URI.create(session.url), listener)
                    .whenComplete((webSocket, ex) -> {
                        synchronized (session) {
                            if (session.listener != listener) {
                                if (webSocket != null) webSocket.abort();
                                return;
                            }
                            session.connecting.set(false);
                            if (ex != null) {
                                scheduleReconnect(
                                        session, "connect failed: " + ex.getMessage(), listener);
                                return;
                            }
                            if (!running
                                    || !properties.getWebSocket().isEnabled()
                                    || sessions.get(session.url) != session) {
                                webSocket.abort();
                                return;
                            }
                            session.reconnectScheduled.set(false);
                            log.info(
                                    "Connected external spot WebSocket url={} subscriptions={}",
                                    session.url,
                                    session.sources.size());
                        }
                    });
        }
    }

    private void scheduleReconnect(WsSession session, String reason) {
        scheduleReconnect(session, reason, null);
    }

    private void scheduleReconnect(
            WsSession session, String reason, SourceWebSocketListener expected) {
        // Lifecycle transitions are infrequent. The check and retirement must be atomic with
        // installing a successor; normal quote parsing needs no lifecycle lock.
        synchronized (session) {
            if (expected != null && session.listener != expected) return;
            if (!running
                    || !properties.getWebSocket().isEnabled()
                    || sessions.get(session.url) != session
                    || !session.reconnectScheduled.compareAndSet(false, true)) return;
            session.listener = null;
            session.sentSubscribeMessages.clear();
            WebSocket webSocket = session.webSocket.getAndSet(null);
            if (webSocket != null) webSocket.abort();
            session.connecting.set(false);
            int attempt = session.reconnectAttempts.incrementAndGet();
            long delayMs = reconnectDelayMillis(attempt);
            log.warn(
                    "Scheduling external spot WebSocket reconnect url={} attempt={} delayMs={}"
                            + " reason={}",
                    session.url,
                    attempt,
                    delayMs,
                    reason);
            if (taskScheduler != null) {
                taskScheduler.schedule(
                        () -> {
                            synchronized (session) {
                                session.reconnectScheduled.set(false);
                                connect(session);
                            }
                        },
                        Instant.now().plusMillis(delayMs));
            }
        }
    }

    private long reconnectDelayMillis(int attempt) {
        long initial =
                Math.max(250L, properties.getWebSocket().getReconnectInitialDelay().toMillis());
        long max = Math.max(initial, properties.getWebSocket().getReconnectMaxDelay().toMillis());
        int exponent = Math.min(Math.max(0, attempt - 1), 10);
        long delay = initial;
        for (int i = 0; i < exponent; i++) {
            delay = Math.min(max, delay * 2);
        }
        long jitter = ThreadLocalRandom.current().nextLong(0, Math.min(1000L, initial) + 1);
        return Math.min(max, delay + jitter);
    }

    void checkIdleSessions() {
        if (!running) {
            return;
        }
        long now = System.currentTimeMillis();
        long idleTimeoutMs = Math.max(1000L, properties.getWebSocket().getIdleTimeout().toMillis());
        sessions.values()
                .forEach(session -> {
                    if (now - session.lastFrameEpochMillis.get() > idleTimeoutMs) {
                        scheduleReconnect(session, "idle timeout");
                    } else if (!session.sources().isEmpty()
                            && session.sources().stream()
                                    .allMatch(source ->
                                            latestSourceQuoteStore
                                                    .latest(source.instrumentId(), source.source())
                                                    .map(quote ->
                                                            !freshQuote(
                                                                    quote,
                                                                    Instant.ofEpochMilli(now)))
                                                    .orElse(false))) {
                        // 收到积压旧帧也会刷新 lastFrame，不能据此认为行情仍然有效。
                        scheduleReconnect(session, "source quotes stale despite incoming frames");
                    }
                });
    }

    private void handlePayload(WsSession session, String payload) {
        if (!running
                || !properties.getWebSocket().isEnabled()
                || sessions.get(session.url) != session) return;
        Instant receivedAt = Instant.now();
        tools.jackson.databind.JsonNode message;
        try {
            message = externalSpotPriceClient.parseWebSocketMessage(payload);
        } catch (RuntimeException invalidMessage) {
            return;
        }
        boolean matched = false;
        for (TrackedSource trackedSource : session.sources()) {
            Optional<SourceQuote> quote =
                    externalSpotPriceClient.parseWebSocketPayload(
                            trackedSource.source(), message, receivedAt);
            if (quote.isPresent() && quote.get().healthy()) {
                latestSourceQuoteStore.put(
                        trackedSource.instrumentId(), trackedSource.source(), quote.get());
                matched |= freshQuote(quote.get(), receivedAt);
            }
        }
        if (matched) {
            session.reconnectAttempts.set(0);
        }
    }

    private boolean freshQuote(SourceQuote quote, Instant now) {
        Duration maxAge = properties.getCalculation().getMaxSourceAge();
        return quote.receivedAt() != null
                && Duration.between(quote.receivedAt(), now).compareTo(maxAge) <= 0
                && (quote.sourceTime() == null
                        || Duration.between(quote.sourceTime(), now).compareTo(maxAge) <= 0);
    }

    private void subscribeNewSources(WebSocket webSocket, WsSession session) {
        for (TrackedSource trackedSource : session.sources()) {
            String message = trackedSource.source().getWebsocketSubscribeMessage();
            if (hasText(message) && session.sentSubscribeMessages.add(message)) {
                enqueueSendText(webSocket, session, message);
            }
        }
    }

    private void enqueueSendText(WebSocket webSocket, WsSession session, String message) {
        synchronized (session.sendLock) {
            session.sendChain =
                    session.sendChain
                            .handle((ignored, err) -> null)
                            .thenCompose(
                                    ignored -> {
                                        if (!running || session.webSocket.get() != webSocket) {
                                            return CompletableFuture.completedFuture(null);
                                        }
                                        CompletableFuture<WebSocket> future =
                                                webSocket.sendText(message, true);
                                        return future == null
                                                ? CompletableFuture.completedFuture(null)
                                                : future.handle((ws, err) -> null);
                                    });
        }
    }

    private boolean hasText(String value) {
        return Guards.hasText(value);
    }

    private class SourceWebSocketListener implements WebSocket.Listener {
        private final WsSession session;
        private final StringBuilder buffer = new StringBuilder();

        private SourceWebSocketListener(WsSession session) {
            this.session = session;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            synchronized (session) {
                if (!running || session.listener != this || sessions.get(session.url) != session) {
                    webSocket.abort();
                    return;
                }
                WebSocket previous = session.webSocket.getAndSet(webSocket);
                if (previous != null && previous != webSocket) {
                    previous.abort();
                }
                session.lastFrameEpochMillis.set(System.currentTimeMillis());
                Set<String> subscribeMessages = new LinkedHashSet<>();
                for (TrackedSource trackedSource : session.sources()) {
                    String message = trackedSource.source().getWebsocketSubscribeMessage();
                    if (hasText(message)) {
                        subscribeMessages.add(message);
                    }
                }
                subscribeMessages.forEach(message -> {
                    session.sentSubscribeMessages.add(message);
                    enqueueSendText(webSocket, session, message);
                });
                webSocket.request(1);
            }
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (session.listener != this) {
                webSocket.abort();
                return CompletableFuture.completedFuture(null);
            }
            session.lastFrameEpochMillis.set(System.currentTimeMillis());
            buffer.append(data);
            if (last) {
                String payload = buffer.toString();
                buffer.setLength(0);
                handlePayload(session, payload);
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            if (session.listener != this) {
                webSocket.abort();
                return CompletableFuture.completedFuture(null);
            }
            session.lastFrameEpochMillis.set(System.currentTimeMillis());
            webSocket.request(1);
            return webSocket.sendPong(message);
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            if (session.listener != this) {
                webSocket.abort();
                return CompletableFuture.completedFuture(null);
            }
            session.lastFrameEpochMillis.set(System.currentTimeMillis());
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            webSocket.abort();
            scheduleReconnect(session, "closed status=" + statusCode + " reason=" + reason, this);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            webSocket.abort();
            scheduleReconnect(session, "error: " + error.getMessage(), this);
        }
    }

    private static class WsSession {
        private final String url;
        private volatile List<TrackedSource> sources = List.of();
        // Identifies the current connection attempt so late callbacks cannot retire its successor.
        private volatile SourceWebSocketListener listener;
        private final Set<String> sentSubscribeMessages = ConcurrentHashMap.newKeySet();
        private final AtomicReference<WebSocket> webSocket = new AtomicReference<>();
        private final AtomicBoolean connecting = new AtomicBoolean();
        private final AtomicBoolean reconnectScheduled = new AtomicBoolean();
        private final AtomicInteger reconnectAttempts = new AtomicInteger();
        private final AtomicLong lastFrameEpochMillis = new AtomicLong(System.currentTimeMillis());
        private final Object sendLock = new Object();
        private CompletableFuture<Void> sendChain = CompletableFuture.completedFuture(null);

        private WsSession(String url, List<TrackedSource> sources) {
            this.url = url;
            updateSources(sources);
        }

        private void updateSources(List<TrackedSource> latestSources) {
            sources = List.copyOf(latestSources);
        }

        private List<TrackedSource> sources() {
            return sources;
        }
    }

    private record TrackedSource(String instrumentId, IndexPriceProperties.SourceConfig source) {}

    public record WebSocketHealth(
            String url,
            int sourceCount,
            boolean connected,
            long frameAgeMillis,
            int reconnectAttempts,
            List<WebSocketSourceHealth> sources) {}

    public record WebSocketSourceHealth(String instrumentId, String exchange, String transport) {}
}
