package com.surprising.gateway.c2c;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.surprising.gateway.c2c.config.C2cR2Properties;
import com.surprising.gateway.c2c.storage.C2cR2Storage;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class C2cR2StorageTest {
    @Test
    void storeReadAndPresignWorkOverJdkHttpClient() throws Exception {
        var objects = new ConcurrentHashMap<String, byte[]>();
        var lastIfNoneMatch = new AtomicReference<String>();
        var lastContentType = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    String path = exchange.getRequestURI().getPath();
                    String method = exchange.getRequestMethod();
                    try {
                        if ("PUT".equals(method)) {
                            lastIfNoneMatch.set(
                                    exchange.getRequestHeaders().getFirst("If-None-Match"));
                            lastContentType.set(
                                    exchange.getRequestHeaders().getFirst("Content-Type"));
                            authorization.set(
                                    exchange.getRequestHeaders().getFirst("Authorization"));
                            byte[] body = exchange.getRequestBody().readAllBytes();
                            if (objects.putIfAbsent(path, body) != null) {
                                exchange.sendResponseHeaders(412, -1);
                                return;
                            }
                            exchange.sendResponseHeaders(200, -1);
                        } else if ("GET".equals(method)) {
                            byte[] body = objects.get(path);
                            if (body == null) {
                                exchange.sendResponseHeaders(404, -1);
                            } else {
                                exchange.sendResponseHeaders(200, body.length);
                                exchange.getResponseBody().write(body);
                            }
                        } else {
                            exchange.sendResponseHeaders(405, -1);
                        }
                    } catch (Exception error) {
                        throw new RuntimeException(error);
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        try {
            var properties = new C2cR2Properties();
            properties.setEnabled(true);
            properties.setType("s3");
            properties.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort());
            properties.setAccessKeyId("test-access-key");
            properties.setSecretAccessKey("test-secret-key");
            properties.setBucket("surprising-test");
            properties.setRegion("auto");
            properties.setPrefix("private/trading/c2c/");
            String key = "c2c/12/" + UUID.randomUUID();
            byte[] payload = "evidence-payload".getBytes(StandardCharsets.UTF_8);

            try (var storage = new C2cR2Storage(properties)) {
                storage.store(key, payload, "image/png");
                assertThat(lastIfNoneMatch.get()).isEqualTo("*");
                assertThat(lastContentType.get()).isEqualTo("image/png");
                assertThat(authorization.get())
                        .contains("AWS4-HMAC-SHA256", "if-none-match", "Signature=");
                org.assertj.core.api.Assertions.assertThatThrownBy(
                                () -> storage.store(key, new byte[] {1}, "image/png"))
                        .isInstanceOf(
                                com.surprising.gateway.provider.exception.GatewayExceptions
                                        .KycDocumentStorageException.class);
                assertThat(storage.read(key)).isEqualTo(payload);

                Map<String, Object> signed = storage.presign(key, "image/png", payload.length);
                assertThat((String) signed.get("uploadUrl"))
                        .startsWith(
                                properties.getEndpoint() + "/surprising-test/private/trading/c2c/")
                        .contains("X-Amz-Signature=");
                @SuppressWarnings("unchecked")
                var headers = (Map<String, String>) signed.get("headers");
                assertThat(headers)
                        .containsEntry("content-length", Integer.toString(payload.length))
                        .containsEntry("content-type", "image/png");
                assertThat(
                                headers.entrySet().stream()
                                        .anyMatch(entry ->
                                                entry.getKey().equalsIgnoreCase("if-none-match")
                                                        && "*".equals(entry.getValue())))
                        .isTrue();
            }
        } finally {
            server.stop(0);
        }
    }
}
