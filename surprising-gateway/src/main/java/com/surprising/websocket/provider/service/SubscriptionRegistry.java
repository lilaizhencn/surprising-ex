package com.surprising.websocket.provider.service;

import com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderBookView;
import com.surprising.trading.api.utils.Guards;
import com.surprising.websocket.api.model.SubscriptionTopic;
import com.surprising.websocket.api.model.WsApiModels.*;
import com.surprising.websocket.provider.config.WebSocketProperties;
import com.surprising.websocket.provider.model.*;
import com.surprising.websocket.provider.model.WsProviderModels.*;
import com.surprising.websocket.provider.session.ClientConnection;
import io.micrometer.core.instrument.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class SubscriptionRegistry {
    public interface RouteLifecycle {
        void subscribed(SubscriptionTopic topic);

        void unsubscribed(SubscriptionTopic topic);
    }

    private volatile RouteLifecycle routeLifecycle;

    public void routeLifecycle(RouteLifecycle listener) {
        this.routeLifecycle = listener;
    }

    private final ObjectMapper objectMapper;
    private final WebSocketProperties properties;
    private final Map<String, ClientConnection> sessions = new ConcurrentHashMap<>();
    private final Map<String, Set<SubscriptionTopic>> sessionTopics = new ConcurrentHashMap<>();
    private final Map<SubscriptionTopic, Set<ClientConnection>> subscribers =
            new ConcurrentHashMap<>();
    private final Map<Long, Set<ClientConnection>> userConnections = new ConcurrentHashMap<>();
    private final LongAdder fanoutBatches = new LongAdder();
    private final LongAdder fanoutMessages = new LongAdder();
    private final LongAdder backpressureRejections = new LongAdder();
    private final DepthSubscriptionFanout depthFanout;

    @Autowired
    public SubscriptionRegistry(
            ObjectMapper objectMapper,
            WebSocketProperties properties,
            MeterRegistry meterRegistry) {
        this(objectMapper, properties);
        registerMeters(meterRegistry);
    }

    public SubscriptionRegistry(ObjectMapper objectMapper, WebSocketProperties properties) {
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.depthFanout =
                new DepthSubscriptionFanout(
                        objectMapper,
                        subscribers,
                        fanoutBatches,
                        fanoutMessages,
                        backpressureRejections,
                        this::disconnect);
    }

    public void add(ClientConnection connection) {
        sessions.put(connection.id(), connection);
        sessionTopics.put(connection.id(), ConcurrentHashMap.newKeySet());
        connection.onClosed(() -> remove(connection));
    }

    public ClientConnection connection(String sessionId) {
        ClientConnection connection = sessions.get(sessionId);
        Guards.rejectStateIf(
                connection == null, () -> "websocket session is not registered: " + sessionId);
        return connection;
    }

    /**
     * Connection changes are serialized per socket; Redis lifecycle callbacks never hold this
     * monitor.
     */
    public void remove(String sessionId) {
        ClientConnection connection = sessions.get(sessionId);
        if (connection != null) remove(connection);
    }

    private void remove(ClientConnection connection) {
        List<SubscriptionTopic> removed;
        synchronized (connection) {
            sessions.remove(connection.id(), connection);
            Set<SubscriptionTopic> topics = sessionTopics.remove(connection.id());
            removed = topics == null ? List.of() : List.copyOf(topics);
            for (SubscriptionTopic topic : removed) removeSubscription(connection, topic);
        }
        connection.close();
        RouteLifecycle lifecycle = routeLifecycle;
        if (lifecycle != null)
            for (SubscriptionTopic topic : removed) lifecycle.unsubscribed(topic);
    }

    /** Fanout only detaches recipients; its socket watcher performs external lease cleanup. */
    private void disconnect(ClientConnection connection) {
        if (sessions.remove(connection.id(), connection)) {
            Set<SubscriptionTopic> topics = sessionTopics.get(connection.id());
            if (topics != null)
                for (SubscriptionTopic topic : topics) removeSubscription(connection, topic);
        }
        connection.close();
    }

    public void subscribe(ClientConnection connection, SubscriptionTopic topic) {
        synchronized (connection) {
            Guards.rejectStateIf(
                    sessions.get(connection.id()) != connection,
                    "websocket session is not registered");
            Set<SubscriptionTopic> topics = sessionTopics.get(connection.id());
            if (topics.contains(topic)) return;
            Guards.rejectStateIf(
                    topics.size() >= properties.getSession().getMaxSubscriptions(),
                    "maximum websocket subscriptions exceeded"); // Install the local recipient
            // first: a synchronous first Core
            // baseline must not be lost.
            topics.add(topic);
            subscribers
                    .computeIfAbsent(topic, ignored -> ConcurrentHashMap.newKeySet())
                    .add(connection);
            depthFanout.registerTopic(topic);
            if (topic.userId() != null) {
                userConnections
                        .computeIfAbsent(topic.userId(), ignored -> ConcurrentHashMap.newKeySet())
                        .add(connection);
            }
            RouteLifecycle lifecycle = routeLifecycle;
            try {
                if (lifecycle != null) lifecycle.subscribed(topic);
            } catch (RuntimeException failure) {
                topics.remove(topic);
                removeSubscription(connection, topic);
                throw failure;
            }
        }
    }

    public void unsubscribe(ClientConnection connection, SubscriptionTopic topic) {
        boolean removed;
        synchronized (connection) {
            Set<SubscriptionTopic> topics = sessionTopics.get(connection.id());
            removed = topics != null && topics.remove(topic);
            if (removed) removeSubscription(connection, topic);
        }
        RouteLifecycle lifecycle = routeLifecycle;
        if (removed && lifecycle != null) lifecycle.unsubscribed(topic);
    }

    private void removeSubscription(ClientConnection connection, SubscriptionTopic topic) {
        depthFanout.removeBaseline(topic, connection.id());
        Set<ClientConnection> connections = subscribers.get(topic);
        if (connections != null) {
            connections.remove(connection);
            if (connections.isEmpty()) {
                subscribers.remove(topic, connections);
                depthFanout.unregisterTopic(topic);
            }
        }
        Long userId = topic.userId();
        if (userId != null) {
            Set<SubscriptionTopic> remaining = sessionTopics.get(connection.id());
            boolean stillSubscribedForUser =
                    remaining != null
                            && remaining.stream().anyMatch(t -> userId.equals(t.userId()));
            if (!stillSubscribedForUser) {
                Set<ClientConnection> indexed = userConnections.get(userId);
                if (indexed != null) {
                    indexed.remove(connection);
                    if (indexed.isEmpty()) userConnections.remove(userId, indexed);
                }
            }
        }
    }

    public List<ClientConnection> connections() {
        return List.copyOf(sessions.values());
    }

    /** Failure notification is local only: no Redis calls on the receiver/conductor thread. */
    public void invalidateRealtime() {
        depthFanout.clear();
        for (ClientConnection connection : connections())
            connection.close(
                    com.surprising.websocket.provider.session.WsCloseStatus.SERVICE_RESTARTED);
    }

    /** Lease cleanup runs on the recovery task after clients have already been closed. */
    public void resetRealtime() {
        invalidateRealtime();
        for (ClientConnection connection : connections()) remove(connection.id());
    }

    public void publish(SubscriptionTopic topic, Object payload, Instant eventTime) {
        fanoutBatches.increment();
        fanoutMessages.increment();
        if (!hasSubscribers(topic)) return;
        boolean binaryMarket = topic.channel().isPublicChannel();
        io.netty.buffer.ByteBuf frame =
                binaryMarket
                        ? com.surprising.gateway.provider.support.MarketDataBinaryCodec
                                .encodeWsPublicEvent(topic, payload, eventTime, objectMapper)
                        : encodeToByteBuf(WsServerMessage.event(topic, payload, eventTime));
        try {
            List<io.netty.buffer.ByteBuf> frames = List.of(frame);
            if (binaryMarket) {
                sendBinaryFramesToTopic(topic, frames, payload, eventTime);
            } else {
                sendFramesToTopic(topic, frames);
                if (!SubscriptionTopic.WILDCARD.equals(topic.instrumentId())) {
                    sendFramesToTopic(topic.withInstrumentId(SubscriptionTopic.WILDCARD), frames);
                }
            }
        } finally {
            frame.release();
        }
    }

    public boolean hasDepthSubscribers(
            com.surprising.product.api.ProductLine productLine, String instrumentId) {
        return depthFanout.hasSubscribers(productLine, instrumentId);
    }

    public void publishDepth(
            SubscriptionTopic topic,
            CoreOrderBookView book,
            String version,
            String entityId,
            Instant eventTime) {
        depthFanout.publishDepth(topic, book, version, entityId, eventTime);
    }

    /** 将同一批次的事件一次性直写 ByteBuf 并零拷贝投递到所有订阅连接。 */
    public void publishBatch(SubscriptionTopic topic, List<?> payloads, Instant eventTime) {
        if (Guards.isEmpty(payloads)) {
            return;
        }
        fanoutBatches.increment();
        fanoutMessages.add(payloads.size());
        if (!hasSubscribers(topic)) return;
        List<io.netty.buffer.ByteBuf> frames = new ArrayList<>(payloads.size());
        try {
            for (Object payload : payloads) {
                frames.add(encodeToByteBuf(WsServerMessage.event(topic, payload, eventTime)));
            }
            sendFramesToTopic(topic, frames);
            if (!topic.channel().isPublicChannel()
                    && !SubscriptionTopic.WILDCARD.equals(topic.instrumentId())) {
                sendFramesToTopic(topic.withInstrumentId(SubscriptionTopic.WILDCARD), frames);
            }
        } finally {
            for (io.netty.buffer.ByteBuf frame : frames) {
                frame.release();
            }
        }
    }

    public void publishUserSnapshot(
            com.surprising.product.api.ProductLine product, long userId, Object payload) {
        Set<ClientConnection> candidates = userConnections.get(userId);
        if (Guards.isEmpty(candidates)) return;
        String encoded = null;
        for (ClientConnection connection : candidates) {
            Set<SubscriptionTopic> topics = sessionTopics.get(connection.id());
            if (topics == null) continue;
            boolean subscribed = false;
            for (SubscriptionTopic topic : topics) {
                if (topic.productLine() == product
                        && topic.userId() != null
                        && topic.userId() == userId) {
                    subscribed = true;
                    break;
                }
            }
            if (!subscribed) continue;
            if (encoded == null) {
                encoded =
                        encode(
                                new WsServerMessage(
                                        "snapshot",
                                        null,
                                        null,
                                        null,
                                        null,
                                        userId,
                                        product,
                                        payload,
                                        null,
                                        Instant.now()));
            }
            if (!connection.send(encoded)) {
                disconnect(connection);
            }
        }
    }

    public List<SubscriptionTopic> topics(WsChannel channel) {
        List<SubscriptionTopic> result = new ArrayList<>();
        for (SubscriptionTopic topic : subscribers.keySet()) {
            if (topic.channel() == channel) result.add(topic);
        }
        return List.copyOf(result);
    }

    public int subscriberCount(SubscriptionTopic topic) {
        return subscribers.getOrDefault(topic, Set.of()).size();
    }

    public int activeConnectionCount() {
        return sessions.size();
    }

    public long authenticatedConnectionCount() {
        return sessions.values().stream()
                .filter(connection -> connection.authenticatedUserId() != null)
                .count();
    }

    public long anonymousConnectionCount() {
        return activeConnectionCount() - authenticatedConnectionCount();
    }

    public long totalSubscriptionCount() {
        return sessionTopics.values().stream().mapToLong(Set::size).sum();
    }

    public int uniqueTopicCount() {
        return subscribers.size();
    }

    public int maxSubscriptionsPerSession() {
        return sessionTopics.values().stream().mapToInt(Set::size).max().orElse(0);
    }

    public int queuedMessageCount() {
        return sessions.values().stream().mapToInt(ClientConnection::queuedMessages).sum();
    }

    public int queueCapacity() {
        return sessions.values().stream().mapToInt(ClientConnection::queueCapacity).sum();
    }

    public long backpressureRejectionCount() {
        return backpressureRejections.sum();
    }

    public List<ChannelMetric> channelMetrics() {
        Map<WsChannel, ChannelAccumulator> metrics = new EnumMap<>(WsChannel.class);
        subscribers.forEach((topic, connections) -> {
            ChannelAccumulator accumulator =
                    metrics.computeIfAbsent(topic.channel(), ignored -> new ChannelAccumulator());
            accumulator.topicCount++;
            accumulator.subscriberCount += connections.size();
        });
        List<ChannelMetric> rows = new ArrayList<>();
        metrics.forEach((channel, accumulator) ->
                rows.add(
                        new ChannelMetric(
                                channel.name(),
                                accumulator.topicCount,
                                accumulator.subscriberCount)));
        rows.sort((left, right) -> left.channel().compareTo(right.channel()));
        return rows;
    }

    private void registerMeters(MeterRegistry meterRegistry) {
        Gauge.builder(
                        "surprising.websocket.connections.active",
                        this,
                        SubscriptionRegistry::activeConnectionCount)
                .description("Active WebSocket client connections on this node")
                .register(meterRegistry);
        Gauge.builder(
                        "surprising.websocket.connections.authenticated",
                        this,
                        SubscriptionRegistry::authenticatedConnectionCount)
                .description("Authenticated WebSocket client connections on this node")
                .register(meterRegistry);
        Gauge.builder(
                        "surprising.websocket.subscriptions.active",
                        this,
                        SubscriptionRegistry::totalSubscriptionCount)
                .description("Active WebSocket subscriptions on this node")
                .register(meterRegistry);
        Gauge.builder(
                        "surprising.websocket.topics.active",
                        this,
                        SubscriptionRegistry::uniqueTopicCount)
                .description("Unique subscribed WebSocket topics on this node")
                .register(meterRegistry);
        Gauge.builder(
                        "surprising.websocket.queue.depth",
                        this,
                        SubscriptionRegistry::queuedMessageCount)
                .description("Queued WebSocket messages across active sessions")
                .register(meterRegistry);
        Gauge.builder(
                        "surprising.websocket.queue.capacity",
                        this,
                        SubscriptionRegistry::queueCapacity)
                .description("Bounded WebSocket queue capacity across active sessions")
                .register(meterRegistry);
        Gauge.builder("surprising.websocket.fanout.batches", fanoutBatches, LongAdder::sum)
                .description("WebSocket 批量 fanout 次数")
                .register(meterRegistry);
        Gauge.builder("surprising.websocket.fanout.messages", fanoutMessages, LongAdder::sum)
                .description("WebSocket fanout 消息数")
                .register(meterRegistry);
        Gauge.builder(
                        "surprising.websocket.backpressure.rejections",
                        backpressureRejections,
                        LongAdder::sum)
                .description("WebSocket 背压导致的连接拒绝次数")
                .register(meterRegistry);
    }

    private String encode(WsServerMessage message) {
        return objectMapper.writeValueAsString(message);
    }

    /** Jackson 直接序列化 UTF-8 字节写入 Netty ByteBuf，消除中间 String 与二次 UTF-8 拷贝。 */
    private io.netty.buffer.ByteBuf encodeToByteBuf(WsServerMessage message) {
        io.netty.buffer.ByteBuf buf = io.netty.buffer.ByteBufAllocator.DEFAULT.buffer(256);
        try (var out = new io.netty.buffer.ByteBufOutputStream(buf)) {
            objectMapper.writeValue((java.io.OutputStream) out, message);
            return buf;
        } catch (Throwable failure) {
            buf.release();
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Failed to encode WebSocket message", failure);
        }
    }

    private void sendBinaryFramesToTopic(
            SubscriptionTopic subscription,
            List<io.netty.buffer.ByteBuf> binaryFrames,
            Object payload,
            Instant eventTime) {
        Set<ClientConnection> connections = subscribers.get(subscription);
        if (Guards.isEmpty(connections)) return;
        String lazyJsonFallback = null;
        for (ClientConnection connection : connections) {
            boolean accepted;
            if (connection.supportsZeroCopyFrames()) {
                accepted = connection.sendBinaryFrames(binaryFrames, List.of());
            } else {
                if (lazyJsonFallback == null) {
                    lazyJsonFallback = encode(WsServerMessage.event(subscription, payload, eventTime));
                }
                accepted = connection.send(lazyJsonFallback);
            }
            if (!accepted) {
                backpressureRejections.increment();
                disconnect(connection);
            }
        }
    }

    private void sendFramesToTopic(
            SubscriptionTopic subscription, List<io.netty.buffer.ByteBuf> frames) {
        Set<ClientConnection> connections = subscribers.get(subscription);
        if (Guards.isEmpty(connections)) return;
        List<String> lazyFallback = null;
        for (ClientConnection connection : connections) {
            boolean accepted;
            if (connection.supportsZeroCopyFrames()) {
                accepted = connection.sendFrames(frames, List.of());
            } else {
                if (lazyFallback == null) {
                    lazyFallback = new ArrayList<>(frames.size());
                    for (io.netty.buffer.ByteBuf frame : frames) {
                        lazyFallback.add(frame.toString(java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
                accepted =
                        lazyFallback.size() == 1
                                ? connection.send(lazyFallback.getFirst())
                                : connection.sendBatch(lazyFallback);
            }
            if (!accepted) {
                backpressureRejections.increment();
                disconnect(connection);
            }
        }
    }

    public boolean hasSubscribers(SubscriptionTopic topic) {
        if (subscriberCount(topic) > 0) return true;
        return !topic.channel().isPublicChannel()
                && !SubscriptionTopic.WILDCARD.equals(topic.instrumentId())
                && subscriberCount(topic.withInstrumentId(SubscriptionTopic.WILDCARD)) > 0;
    }

    private void fanout(SubscriptionTopic topic, List<String> messages) {
        sendEncoded(topic, null, messages);
        if (!topic.channel().isPublicChannel()
                && !SubscriptionTopic.WILDCARD.equals(topic.instrumentId())) {
            sendEncoded(topic.withInstrumentId(SubscriptionTopic.WILDCARD), null, messages);
        }
    }

    private void sendEncoded(
            SubscriptionTopic subscription, String singleMessage, List<String> messages) {
        Set<ClientConnection> connections = subscribers.get(subscription);
        if (Guards.isEmpty(connections)) return;
        List<io.netty.buffer.ByteBuf> frames = null;
        List<String> batchView = null;
        try {
            for (ClientConnection connection : connections) {
                boolean accepted;
                if (connection.supportsZeroCopyFrames()) {
                    if (frames == null) {
                        if (singleMessage != null) {
                            frames =
                                    List.of(
                                            io.netty.buffer.ByteBufUtil.writeUtf8(
                                                    io.netty.buffer.ByteBufAllocator.DEFAULT,
                                                    singleMessage));
                            batchView = List.of(singleMessage);
                        } else {
                            frames = new ArrayList<>(messages.size());
                            for (String msg : messages) {
                                frames.add(
                                        io.netty.buffer.ByteBufUtil.writeUtf8(
                                                io.netty.buffer.ByteBufAllocator.DEFAULT, msg));
                            }
                            batchView = messages;
                        }
                    }
                    accepted = connection.sendFrames(frames, batchView);
                } else if (singleMessage != null) {
                    accepted = connection.send(singleMessage);
                } else {
                    accepted =
                            messages.size() == 1
                                    ? connection.send(messages.getFirst())
                                    : connection.sendBatch(messages);
                }
                if (!accepted) {
                    backpressureRejections.increment();
                    disconnect(connection);
                }
            }
        } finally {
            if (frames != null) {
                for (io.netty.buffer.ByteBuf frame : frames) {
                    frame.release();
                }
            }
        }
    }

    public SubscriptionTopic publicTopic(WsChannel channel, String instrumentId) {
        return new SubscriptionTopic(channel, instrumentId, null, null);
    }

    private static final class ChannelAccumulator {
        private int topicCount;
        private int subscriberCount;
    }

    public WebSocketAdminMetrics metrics(String adminUserId, String adminUsername) {
        return new WebSocketAdminMetrics(
                java.time.Instant.now(),
                adminUserId,
                adminUsername,
                activeConnectionCount(),
                authenticatedConnectionCount(),
                anonymousConnectionCount(),
                totalSubscriptionCount(),
                uniqueTopicCount(),
                maxSubscriptionsPerSession(),
                channelMetrics());
    }
}
