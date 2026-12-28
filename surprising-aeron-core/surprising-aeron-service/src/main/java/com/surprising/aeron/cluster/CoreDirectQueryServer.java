package com.surprising.aeron.cluster;

import com.surprising.aeron.config.ClusterTopology;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.WireMessageKind;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;

/**
 * Core 旁路只读查询服务端：接收客户端的只读 QUERY 二进制帧并投递到 Cluster Owner 线程执行，
 * 绝不写入 Aeron Cluster Raft 共识日志；同时响应 length==0 的轻量重放进度/健康探活。
 */
@Slf4j
public final class CoreDirectQueryServer implements AutoCloseable {
    private static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MILLIS = 30_000;
    private static final long QUERY_TIMEOUT_SECONDS = 15L;

    private final ServerSocket serverSocket;
    private final AeronClusterEventHandler handler;
    private final ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean();

    private CoreDirectQueryServer(ServerSocket serverSocket, AeronClusterEventHandler handler) {
        this.serverSocket = serverSocket;
        this.handler = handler;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    public static CoreDirectQueryServer start(
            ClusterTopology topology, AeronClusterEventHandler handler) throws IOException {
        Objects.requireNonNull(topology, "topology");
        Objects.requireNonNull(handler, "handler");
        int port = ProductLineClusterLayout.directQueryPort(topology.productLine(), topology.nodeId());
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(port), 128);
        CoreDirectQueryServer server = new CoreDirectQueryServer(socket, handler);
        server.executor.execute(server::acceptLoop);
        log.info(
                "Aeron core direct query server started productLine={} nodeId={} port={}",
                topology.productLine(),
                topology.nodeId(),
                port);
        return server;
    }

    private void acceptLoop() {
        while (!closed.get()) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                client.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
                executor.execute(() -> handleConnection(client));
            } catch (IOException ex) {
                if (!closed.get()) {
                    log.warn("Direct query accept error: {}", ex.getMessage());
                }
            }
        }
    }

    private void handleConnection(Socket socket) {
        try (socket;
                var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()))) {
            while (!closed.get()) {
                int length;
                try {
                    length = in.readInt();
                } catch (EOFException | SocketTimeoutException done) {
                    return;
                }
                if (length == 0) {
                    byte[] statusBytes = handler.statusSummary().getBytes(StandardCharsets.UTF_8);
                    out.writeInt(statusBytes.length);
                    out.write(statusBytes);
                    out.flush();
                    continue;
                }
                if (length < 0 || length > MAX_FRAME_BYTES) {
                    return;
                }
                byte[] requestBytes = new byte[length];
                in.readFully(requestBytes);
                CoreMessage message;
                try {
                    message = CoreMessageCodec.decode(requestBytes);
                } catch (RuntimeException invalid) {
                    return;
                }
                if (message.header().kind() != WireMessageKind.QUERY) {
                    return;
                }
                CompletableFuture<CoreResponse> future = handler.submitDirectQuery(message);
                CoreResponse response;
                try {
                    response = future.get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (ExecutionException ex) {
                    if (ex.getCause() instanceof AeronClusterEventHandler.NotLeaderException) {
                        out.writeInt(-1);
                        out.flush();
                        continue;
                    }
                    return;
                } catch (TimeoutException | InterruptedException ex) {
                    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                    return;
                }
                byte[] responsePayload = CoreProtocol.responsePayload(response);
                out.writeInt(responsePayload.length);
                out.write(responsePayload);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
        executor.shutdownNow();
    }
}
