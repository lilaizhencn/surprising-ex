package com.surprising.aeron.support.egress;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.service.core.TradingCoreOwner;
import io.aeron.Publication;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.codecs.*;
import io.aeron.cluster.service.*;
import java.util.Objects;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/** 交易步骤 6：在 Cluster 回调线程立即编码和发送 Owner 已完成的响应。 */
public final class ClusterServiceEgress {
    public static final long NO_SESSION_ID = -1L;
    private static final byte[] EMPTY = new byte[0];
    private static final int MAX_RESPONSE_PAYLOAD = 16 * 1024 * 1024;
    private final DeferredSessionResponses deferred = new DeferredSessionResponses();
    private final UnsafeBuffer sendBuffer = new UnsafeBuffer(new byte[0]);
    private byte[] sendScratch = EMPTY;
    private final org.eclipse.collections.impl.map.mutable.primitive.LongObjectHashMap<
                    TransportSession>
            sessions = new org.eclipse.collections.impl.map.mutable.primitive.LongObjectHashMap<>();
    private final EgressFactory egressFactory;
    private Cluster cluster;
    private boolean closeRequests;
    private long epoch;
    private long leadershipTermId;

    @FunctionalInterface
    public interface EgressFactory {
        SessionEgress open(Cluster cluster, ClientSession session);
    }

    /** 一个会话响应通道的最小发送和关闭契约，只有 Cluster 回调线程使用。 */
    public interface SessionEgress {
        long offer(
                long leadershipTermId, long timestamp, DirectBuffer source, int offset, int length);

        void close();
    }

    public ClusterServiceEgress() {
        this(SessionResponsePublication::new);
    }

    public ClusterServiceEgress(EgressFactory egressFactory) {
        this.egressFactory = Objects.requireNonNull(egressFactory);
    }

    public void start(Cluster cluster) {
        this.cluster = Objects.requireNonNull(cluster);
        epoch = 0;
        leadershipTermId = 0;
    }

    public TransportSession transportSession(ClientSession session) {
        TransportSession transport = sessions.get(session.id());
        if (transport == null) {
            transport = new TransportSession(session);
            sessions.put(session.id(), transport);
            if (cluster.role() == Cluster.Role.LEADER) transport.connect();
        }
        return transport;
    }

    public void closeSession(ClientSession session) {
        if (session == null) return;
        deferred.remove(session.id());
        TransportSession transport = sessions.remove(session.id());
        if (transport != null) transport.disconnect();
    }

    public void flushSessionClosures() {
        if (!closeRequests) return;
        closeRequests = false;
        sessions.forEachValue(session -> {
            if (session.closeRequested && !session.actual.isClosing()) session.actual.close();
        });
    }

    public long onRoleChange(Cluster.Role role) {
        long next = ++epoch;
        deferred.clear();
        sessions.forEachValue(session -> {
            if (role == Cluster.Role.LEADER) session.connect();
            else session.disconnect();
        });
        return next;
    }

    public void leadershipTerm(long termId) {
        leadershipTermId = termId;
    }

    public void publishResponse(
            TradingCoreOwner processor,
            long sessionId,
            CoreMessageHeader header,
            CoreResponse response,
            long committedSequence,
            long ownerEpoch) {
        try {
            if (ownerEpoch != epoch || cluster == null || cluster.role() != Cluster.Role.LEADER)
                return;
            TransportSession session = sessions.get(sessionId);
            if (session == null || session.isClosing()) return;
            int length = CoreMessageCodec.encodedResponseLength(header, response);
            if (length > MAX_RESPONSE_PAYLOAD) {
                session.close();
                return;
            }
            if (sendScratch.length < length) {
                sendScratch = new byte[length];
                sendBuffer.wrap(sendScratch);
            }
            CoreMessageCodec.encodeResponse(header, response, committedSequence, sendScratch);
            deferred.offer(session, sendBuffer, length);
        } finally {
            if (processor != null) processor.releaseResponse(response);
        }
    }

    public int drainResponses() {
        return deferred.size() == 0 ? 0 : deferred.poll(System.nanoTime(), 256);
    }

    public void clear() {
        deferred.clear();
        sessions.forEachValue(TransportSession::disconnect);
        sessions.clear();
    }

    /** 回调线程独占的实际会话句柄，保存响应通道与待关闭状态。不会交给 Owner 调用网络 API。 */
    public final class TransportSession {
        private final ClientSession actual;

        @Accessors(fluent = true, chain = false)
        @Getter
        private final long id;

        private boolean closeRequested;
        private SessionEgress egress;

        private TransportSession(ClientSession actual) {
            this.actual = actual;
            this.id = actual.id();
        }

        private void connect() {
            if (egress == null) egress = egressFactory.open(cluster, actual);
        }

        private void disconnect() {
            if (egress != null) {
                egress.close();
                egress = null;
            }
        }

        boolean isClosing() {
            return closeRequested || actual.isClosing();
        }

        void close() {
            closeRequested = true;
            closeRequests = true;
        }

        long offer(DirectBuffer buffer, int offset, int length) {
            return egress == null
                    ? io.aeron.Publication.NOT_CONNECTED
                    : egress.offer(leadershipTermId, cluster.time(), buffer, offset, length);
        }
    }

    /** 实际 Aeron 会话响应出口，持有独立 Publication 和复用会话头，由回调线程发送与关闭。 */
    static final class SessionResponsePublication implements SessionEgress {
        private final Publication publication;
        private final UnsafeBuffer header =
                new UnsafeBuffer(new byte[AeronCluster.SESSION_HEADER_LENGTH]);
        private final SessionMessageHeaderEncoder encoder = new SessionMessageHeaderEncoder();

        SessionResponsePublication(Cluster cluster, ClientSession session) {
            publication =
                    cluster.aeron()
                            .addPublication(session.responseChannel(), session.responseStreamId());
            encoder.wrapAndApplyHeader(header, 0, new MessageHeaderEncoder())
                    .clusterSessionId(session.id());
        }

        @Override
        public long offer(
                long leadershipTermId,
                long timestamp,
                DirectBuffer source,
                int offset,
                int length) {
            encoder.leadershipTermId(leadershipTermId).timestamp(timestamp);
            return publication.offer(header, 0, header.capacity(), source, offset, length, null);
        }

        @Override
        public void close() {
            publication.close();
        }
    }
}
