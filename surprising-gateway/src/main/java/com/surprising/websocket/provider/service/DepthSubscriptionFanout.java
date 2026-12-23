package com.surprising.websocket.provider.service;

import com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderBookView;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import com.surprising.websocket.api.model.SubscriptionTopic;
import com.surprising.websocket.api.model.WsApiModels.*;
import com.surprising.websocket.provider.model.WsProviderModels.DepthUpdate;
import com.surprising.websocket.provider.session.ClientConnection;
import io.netty.buffer.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import tools.jackson.databind.ObjectMapper;

/** L2 深度订阅的基线追踪、增量编码与零拷贝扇出分发器。 */
final class DepthSubscriptionFanout {
    private record DepthBookKey(ProductLine productLine, String instrumentId) {}

    private static final class EncodedDepth {
        static final EncodedDepth EMPTY = new EncodedDepth(null, null);
        final String message;
        final ByteBuf frame;

        EncodedDepth(String message, ByteBuf frame) {
            this.message = message;
            this.frame = frame;
        }
    }

    private final ObjectMapper objectMapper;
    private final Map<SubscriptionTopic, Set<ClientConnection>> subscribers;
    private final LongAdder fanoutBatches;
    private final LongAdder fanoutMessages;
    private final LongAdder backpressureRejections;
    private final Consumer<ClientConnection> disconnectHandler;
    // Last book accepted by each connection queue; immutable Core views are shared, never copied.
    private final Map<SubscriptionTopic, Map<String, CoreOrderBookView>> depthBaselines =
            new ConcurrentHashMap<>();
    private final Map<DepthBookKey, Set<SubscriptionTopic>> depthTopics = new ConcurrentHashMap<>();

    DepthSubscriptionFanout(
            ObjectMapper objectMapper,
            Map<SubscriptionTopic, Set<ClientConnection>> subscribers,
            LongAdder fanoutBatches,
            LongAdder fanoutMessages,
            LongAdder backpressureRejections,
            Consumer<ClientConnection> disconnectHandler) {
        this.objectMapper = objectMapper;
        this.subscribers = subscribers;
        this.fanoutBatches = fanoutBatches;
        this.fanoutMessages = fanoutMessages;
        this.backpressureRejections = backpressureRejections;
        this.disconnectHandler = disconnectHandler;
    }

    void registerTopic(SubscriptionTopic topic) {
        if (topic.channel() == WsChannel.DEPTH && topic.productLine() != null) {
            depthTopics
                    .computeIfAbsent(
                            new DepthBookKey(topic.productLine(), topic.instrumentId()),
                            ignored -> ConcurrentHashMap.newKeySet())
                    .add(topic);
        }
    }

    void removeBaseline(SubscriptionTopic topic, String sessionId) {
        var baselines = depthBaselines.get(topic);
        if (baselines == null) return;
        baselines.remove(sessionId);
        if (baselines.isEmpty()) depthBaselines.remove(topic);
    }

    void unregisterTopic(SubscriptionTopic topic) {
        if (topic.channel() == WsChannel.DEPTH && topic.productLine() != null) {
            var key = new DepthBookKey(topic.productLine(), topic.instrumentId());
            Set<SubscriptionTopic> activeDepthTopics = depthTopics.get(key);
            if (activeDepthTopics != null) {
                activeDepthTopics.remove(topic);
                if (activeDepthTopics.isEmpty()) {
                    depthTopics.remove(key, activeDepthTopics);
                }
            }
        }
    }

    void clear() {
        depthBaselines.clear();
        depthTopics.clear();
    }

    boolean hasSubscribers(ProductLine productLine, String instrumentId) {
        if (productLine == null || instrumentId == null) return false;
        Set<SubscriptionTopic> active =
                depthTopics.get(new DepthBookKey(productLine, instrumentId));
        return active != null && !active.isEmpty();
    }

    void publishDepth(
            SubscriptionTopic topic,
            CoreOrderBookView book,
            String version,
            String entityId,
            Instant eventTime) {
        Guards.rejectIf(
                topic.channel() != WsChannel.DEPTH || topic.productLine() == null,
                "depth requires an explicit product line");
        Set<SubscriptionTopic> active =
                depthTopics.get(new DepthBookKey(topic.productLine(), topic.instrumentId()));
        if (Guards.isEmpty(active)) return;
        for (SubscriptionTopic subscribedTopic : active) {
            publishDepthForTopic(subscribedTopic, book, version, entityId, eventTime);
        }
    }

    private void publishDepthForTopic(
            SubscriptionTopic topic,
            CoreOrderBookView book,
            String version,
            String entityId,
            Instant eventTime) {
        var connections = subscribers.get(topic);
        if (Guards.isEmpty(connections)) return;
        int maxDepth = topic.effectiveDepth();
        var baselines = depthBaselines.computeIfAbsent(topic, ignored -> new ConcurrentHashMap<>());
        List<ClientConnection> failed = null;
        var encodedByBaseline = new IdentityHashMap<CoreOrderBookView, EncodedDepth>();
        try {
            synchronized (baselines) {
                for (ClientConnection connection : connections) {
                    var previous = baselines.get(connection.id());
                    if (previous != null && book.exportSequence() <= previous.exportSequence())
                        continue;
                    EncodedDepth encoded = encodedByBaseline.get(previous);
                    if (encoded == null) {
                        var update = DepthUpdate.between(previous, book, maxDepth);
                        if (topic.depth() != null
                                && previous != null
                                && update.bids().isEmpty()
                                && update.asks().isEmpty()) {
                            encoded = EncodedDepth.EMPTY;
                        } else {
                            ByteBuf frame =
                                    com.surprising.gateway.provider.support.MarketDataBinaryCodec
                                            .encodeWsDepth(
                                                    topic, version, entityId, update, eventTime);
                            String fallback =
                                    connection.supportsZeroCopyFrames()
                                            ? null
                                            : objectMapper.writeValueAsString(
                                                    WsServerMessage.event(
                                                            topic,
                                                            new RealtimeWebSocketDispatcher
                                                                    .VersionedEvent(
                                                                    version, entityId, update),
                                                            eventTime));
                            encoded = new EncodedDepth(fallback, frame);
                        }
                        encodedByBaseline.put(previous, encoded);
                    }
                    if (encoded == EncodedDepth.EMPTY) continue;
                    fanoutBatches.increment();
                    fanoutMessages.increment();
                    boolean accepted;
                    if (connection.supportsZeroCopyFrames()) {
                        accepted = connection.sendBinaryFrames(List.of(encoded.frame), List.of());
                    } else {
                        String fallback = encoded.message;
                        if (fallback == null) {
                            var update = DepthUpdate.between(previous, book, maxDepth);
                            fallback =
                                    objectMapper.writeValueAsString(
                                            WsServerMessage.event(
                                                    topic,
                                                    new RealtimeWebSocketDispatcher.VersionedEvent(
                                                            version, entityId, update),
                                                    eventTime));
                            encoded = new EncodedDepth(fallback, encoded.frame);
                            encodedByBaseline.put(previous, encoded);
                        }
                        accepted = connection.send(fallback);
                    }
                    if (accepted) baselines.put(connection.id(), book);
                    else {
                        backpressureRejections.increment();
                        if (failed == null) failed = new ArrayList<>();
                        failed.add(connection);
                    }
                }
            }
        } finally {
            for (EncodedDepth encoded : encodedByBaseline.values()) {
                if (encoded.frame != null) {
                    encoded.frame.release();
                }
            }
        }
        // Disconnect and lease cleanup may perform external I/O; never under the topic baseline
        // lock.
        if (failed != null)
            for (ClientConnection connection : failed) disconnectHandler.accept(connection);
    }
}
