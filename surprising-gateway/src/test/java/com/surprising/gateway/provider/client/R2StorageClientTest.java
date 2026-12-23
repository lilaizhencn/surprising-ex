package com.surprising.gateway.provider.client;

import static org.assertj.core.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.file.*;
import java.time.*;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class R2StorageClientTest {
    private static R2StorageClient client(String endpoint) {
        return new R2StorageClient(
                URI.create(endpoint),
                "bucket",
                "auto",
                "test-access",
                "test-secret",
                Duration.ofSeconds(5),
                Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC));
    }

    @Test
    void matchesIndependentS3Signatures() {
        // Reference values generated with botocore S3SigV4QueryAuth and S3SigV4Auth.
        try (var client = client("https://storage.example:8443/")) {
            String key = "private/a b+.png";
            var signed =
                    client.presignPut(
                            key,
                            Map.of(
                                    "Content-Type",
                                    "image/png",
                                    "If-None-Match",
                                    "*",
                                    "Content-Length",
                                    "123"),
                            300);
            assertThat(signed.expiresAt()).isEqualTo(Instant.parse("2026-01-02T03:09:05Z"));
            assertThat(signed.url().toString())
                    .isEqualTo(
                            "https://storage.example:8443/bucket/private/a%20b%2B.png?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=test-access%2F20260102%2Fauto%2Fs3%2Faws4_request&X-Amz-Date=20260102T030405Z&X-Amz-Expires=300&X-Amz-SignedHeaders=content-length%3Bcontent-type%3Bhost%3Bif-none-match&X-Amz-Signature=66ada7f1c5d7678f81165dc5c03d3c2fac3f69c3e05798af47c5f109740b9d1a");
            var request =
                    client.request(
                            "PUT",
                            key,
                            BodyPublishers.ofString("test"),
                            Map.of("Content-Type", "image/png", "If-None-Match", "*"));
            assertThat(request.headers().firstValue("Authorization").orElseThrow())
                    .endsWith(
                            "Signature=514b93fa0cebb5c1de051b28c98f0129742756fdb55951d6976f3a880a6b0bc1");
        }
    }

    @Test
    void streamsFileBoundsDownloadsAndDeletes(@TempDir Path dir) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var uploaded = new AtomicReference<byte[]>();
        var cache = new AtomicReference<String>();
        server.createContext(
                "/api/bucket/content/video.mp4",
                exchange -> {
                    try (exchange) {
                        switch (exchange.getRequestMethod()) {
                            case "PUT" -> {
                                uploaded.set(exchange.getRequestBody().readAllBytes());
                                cache.set(exchange.getRequestHeaders().getFirst("Cache-Control"));
                                exchange.sendResponseHeaders(200, -1);
                            }
                            case "GET" -> {
                                if (uploaded.get() == null) exchange.sendResponseHeaders(404, -1);
                                else {
                                    exchange.sendResponseHeaders(200, 0);
                                    exchange.getResponseBody().write(uploaded.get());
                                }
                            }
                            case "DELETE" -> {
                                uploaded.set(null);
                                exchange.sendResponseHeaders(204, -1);
                            }
                            default -> exchange.sendResponseHeaders(405, -1);
                        }
                    }
                });
        server.start();
        try (var client = client("http://127.0.0.1:" + server.getAddress().getPort() + "/api/")) {
            var file = Files.writeString(dir.resolve("video.mp4"), "video");
            String key = "content/video.mp4";
            client.put(
                    key,
                    BodyPublishers.ofFile(file),
                    Map.of(
                            "content-type",
                            "video/mp4",
                            "cache-control",
                            "public,max-age=31536000,immutable"));
            assertThat(cache.get()).isEqualTo("public,max-age=31536000,immutable");
            assertThat(client.get(key, 5)).isEqualTo(Files.readAllBytes(file));
            assertThatThrownBy(() -> client.get(key, 4))
                    .isInstanceOf(java.io.UncheckedIOException.class);
            client.delete(key);
            assertThatThrownBy(() -> client.get(key, 5)).hasMessageContaining("404");
        } finally {
            server.stop(0);
        }
    }
}
