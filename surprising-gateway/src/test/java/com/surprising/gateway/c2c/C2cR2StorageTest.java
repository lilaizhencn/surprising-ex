package com.surprising.gateway.c2c;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.surprising.gateway.c2c.config.C2cR2Properties;
import com.surprising.gateway.c2c.storage.C2cR2Storage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class C2cR2StorageTest {
    @Test
    void storeReadAndPresignWorkOverUrlConnectionHttpClient() throws Exception {
        var objects = new ConcurrentHashMap<String, byte[]>();
        var lastIfNoneMatch = new AtomicReference<String>();
        var lastContentType = new AtomicReference<String>();
        var lastUserAgent = new AtomicReference<String>();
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
                            lastUserAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
                            byte[] raw = exchange.getRequestBody().readAllBytes();
                            byte[] body =
                                    "aws-chunked"
                                                    .equalsIgnoreCase(
                                                            exchange.getRequestHeaders()
                                                                    .getFirst("Content-Encoding"))
                                            ? decodeAwsChunked(raw)
                                            : raw;
                            objects.put(path, body);
                            String md5 =
                                    HexFormat.of()
                                            .formatHex(
                                                    MessageDigest.getInstance("MD5").digest(body));
                            exchange.getResponseHeaders().add("ETag", "\"" + md5 + "\"");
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
                assertThat(lastUserAgent.get()).contains("http/UrlConnection");
                assertThat(storage.read(key)).isEqualTo(payload);

                Map<String, Object> signed = storage.presign(key, "image/png", payload.length);
                assertThat((String) signed.get("uploadUrl"))
                        .startsWith(
                                properties.getEndpoint() + "/surprising-test/private/trading/c2c/")
                        .contains("X-Amz-Signature=");
                @SuppressWarnings("unchecked")
                var headers = (Map<String, String>) signed.get("headers");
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

    private static byte[] decodeAwsChunked(byte[] raw) throws IOException {
        var out = new ByteArrayOutputStream();
        int i = 0;
        while (i < raw.length) {
            int lineEnd = i;
            while (lineEnd + 1 < raw.length
                    && !(raw[lineEnd] == '\r' && raw[lineEnd + 1] == '\n')) {
                lineEnd++;
            }
            String header = new String(raw, i, lineEnd - i, StandardCharsets.US_ASCII);
            int semi = header.indexOf(';');
            int chunkLen = Integer.parseInt(semi >= 0 ? header.substring(0, semi) : header, 16);
            i = lineEnd + 2;
            if (chunkLen == 0) break;
            out.write(raw, i, chunkLen);
            i += chunkLen + 2;
        }
        return out.toByteArray();
    }
}
