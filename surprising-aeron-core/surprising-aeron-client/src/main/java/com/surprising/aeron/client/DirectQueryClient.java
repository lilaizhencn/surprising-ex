package com.surprising.aeron.client;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.WireMessageKind;
import com.surprising.product.api.ProductLine;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 旁路只读查询客户端：直接通过 Core 节点暴露的 TCP 二进制帧端口查询状态，彻底绕过 Aeron Cluster Raft 共识日志与归档。
 * 协议帧格式：[4B big-endian length][payload]；length == 0 表示轻量状态/重放进度探活，响应 length == -1 表示非 Leader。
 */
public final class DirectQueryClient implements AutoCloseable {
    private static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;
    private static final int MAX_POOLED_CONNECTIONS = 16;

    private final ProductLine productLine;
    private final List<String> hostnames;
    private final int timeoutMillis;
    private final AtomicInteger preferredMember = new AtomicInteger(0);
    private final ConcurrentLinkedQueue<Connection> pool = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public DirectQueryClient(ProductLine productLine, List<String> hostnames, Duration timeout) {
        this.productLine = Objects.requireNonNull(productLine, "productLine");
        ProductLineClusterLayout.requireHostnames(hostnames);
        this.hostnames = List.copyOf(hostnames);
        long millis = timeout == null ? 5_000L : Math.max(500L, timeout.toMillis());
        this.timeoutMillis = (int) Math.min(Integer.MAX_VALUE, millis);
    }

    public CoreResponse query(CoreMessage message) {
        CoreGuards.rejectStateIf(closed.get(), "DirectQueryClient is closed");
        CoreGuards.rejectIf(
                message == null || message.header().kind() != WireMessageKind.QUERY,
                "direct query requires QUERY message");
        byte[] encoded = CoreMessageCodec.encode(message);
        int memberCount = hostnames.size();
        int start = Math.floorMod(preferredMember.get(), memberCount);
        Exception lastFailure = null;
        int attempts = Math.max(2, memberCount * 2);
        for (int attempt = 0; attempt < attempts; attempt++) {
            int memberId = (start + attempt) % memberCount;
            Connection conn = null;
            boolean reusable = false;
            try {
                conn = borrowConnection(memberId);
                byte[] responseBytes = conn.exchange(encoded);
                if (responseBytes == null) {
                    // -1 表示该节点尚未成为 LEADER
                    reusable = true;
                    lastFailure =
                            new IllegalStateException(
                                    "Core node is not leader memberId=" + memberId);
                    continue;
                }
                reusable = true;
                preferredMember.set(memberId);
                return CoreProtocol.decodeResponse(responseBytes);
            } catch (IOException ex) {
                lastFailure = ex;
            } finally {
                if (conn != null) {
                    if (reusable && !closed.get() && pool.size() < MAX_POOLED_CONNECTIONS) {
                        pool.offer(conn);
                    } else {
                        conn.closeQuietly();
                    }
                }
            }
        }
        throw new IllegalStateException(
                "Direct query failed productLine=" + productLine, lastFailure);
    }

    /** 轻量探活与重放进度查询（不要求节点已成为 LEADER）。 */
    public String probeStatus() {
        CoreGuards.rejectStateIf(closed.get(), "DirectQueryClient is closed");
        int memberCount = hostnames.size();
        int start = Math.floorMod(preferredMember.get(), memberCount);
        IOException lastFailure = null;
        for (int attempt = 0; attempt < memberCount; attempt++) {
            int memberId = (start + attempt) % memberCount;
            try (Connection conn = openConnection(memberId)) {
                byte[] response = conn.exchangeStatus();
                return new String(response, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                lastFailure = ex;
            }
        }
        throw new IllegalStateException(
                "Direct status probe failed productLine=" + productLine, lastFailure);
    }

    private Connection borrowConnection(int memberId) throws IOException {
        Connection candidate;
        while ((candidate = pool.poll()) != null) {
            if (candidate.memberId == memberId && candidate.isOpen()) {
                return candidate;
            }
            candidate.closeQuietly();
        }
        return openConnection(memberId);
    }

    private Connection openConnection(int memberId) throws IOException {
        String host = hostnames.get(memberId);
        int port = ProductLineClusterLayout.directQueryPort(productLine, memberId);
        Socket socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(timeoutMillis);
        socket.connect(new InetSocketAddress(host, port), Math.min(timeoutMillis, 3_000));
        return new Connection(memberId, socket);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Connection conn;
        while ((conn = pool.poll()) != null) {
            conn.closeQuietly();
        }
    }

    private static final class Connection implements AutoCloseable {
        final int memberId;
        private final Socket socket;
        private final DataInputStream in;
        private final DataOutputStream out;

        Connection(int memberId, Socket socket) throws IOException {
            this.memberId = memberId;
            this.socket = socket;
            this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            this.out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        }

        boolean isOpen() {
            return !socket.isClosed() && socket.isConnected();
        }

        byte[] exchange(byte[] payload) throws IOException {
            out.writeInt(payload.length);
            out.write(payload);
            out.flush();
            int len = in.readInt();
            if (len == -1) return null;
            if (len < 0 || len > MAX_FRAME_BYTES) {
                throw new IOException("invalid direct query response length: " + len);
            }
            byte[] response = new byte[len];
            in.readFully(response);
            return response;
        }

        byte[] exchangeStatus() throws IOException {
            out.writeInt(0);
            out.flush();
            int len = in.readInt();
            if (len < 0 || len > 65_536) {
                throw new IOException("invalid direct status response length: " + len);
            }
            byte[] response = new byte[len];
            in.readFully(response);
            return response;
        }

        void closeQuietly() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public void close() {
            closeQuietly();
        }
    }
}
