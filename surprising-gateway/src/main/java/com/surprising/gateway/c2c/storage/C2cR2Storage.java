package com.surprising.gateway.c2c.storage;

import com.surprising.gateway.c2c.config.C2cR2Properties;
import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.provider.client.R2StorageClient;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.exception.GatewayExceptions.*;
import com.surprising.gateway.provider.storage.KycDocumentStorageService;
import com.surprising.trading.api.utils.Guards;
import java.net.URI;
import java.net.http.HttpRequest.BodyPublishers;
import java.time.*;
import java.util.*;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/** 桶和路径由服务端固定，交易对象不可覆盖。 */
@Component
@EnableConfigurationProperties(C2cR2Properties.class)
public class C2cR2Storage implements AutoCloseable {
    private final C2cR2Properties properties;
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private final R2StorageClient client;
    private final KycDocumentStorageService filesystem;

    public C2cR2Storage(C2cR2Properties properties) {
        this.properties = properties;
        if (!properties.isEnabled()) {
            client = null;
            filesystem = null;
            return;
        }
        if (!properties.getPrefix().matches("private/trading/c2c/[A-Za-z0-9/_-]*")
                || properties.getPrefix().contains("//")
                || !properties.getPrefix().endsWith("/"))
            throw new IllegalStateException("C2C 文件目录配置无效");
        if ("filesystem".equals(properties.getType())) {
            var local = new GatewayProperties();
            local.getKycDocuments().setEnabled(true);
            local.getKycDocuments().setType("filesystem");
            local.getKycDocuments().setRootPath(properties.getRootPath());
            filesystem = new KycDocumentStorageService(local);
            client = null;
            return;
        }
        if (!"s3".equals(properties.getType())
                || properties.getEndpoint().isBlank()
                || properties.getAccessKeyId().isBlank()
                || properties.getSecretAccessKey().isBlank()
                || !properties.getBucket().matches("[a-z0-9][a-z0-9.-]{2,62}")
                || properties.getPresignedUrlExpirySeconds() < 30
                || properties.getPresignedUrlExpirySeconds() > 900)
            throw new IllegalStateException("C2C R2 配置不完整");
        URI endpoint = URI.create(properties.getEndpoint());
        if (endpoint.getHost() == null
                || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null
                || !("https".equals(endpoint.getScheme())
                        || ("http".equals(endpoint.getScheme())
                                && Set.of("127.0.0.1", "localhost").contains(endpoint.getHost()))))
            throw new IllegalStateException("C2C R2 端点配置无效");
        client =
                new R2StorageClient(
                        endpoint,
                        properties.getBucket(),
                        properties.getRegion(),
                        properties.getAccessKeyId(),
                        properties.getSecretAccessKey(),
                        Duration.ofSeconds(20),
                        Clock.systemUTC());
        filesystem = null;
    }

    public void ensureEnabled() {
        if (!properties.isEnabled())
            throw new KycDocumentStorageUnavailableException("C2C storage is disabled");
    }

    public void store(String key, byte[] bytes, String mime) {
        ensureEnabled();
        String object = objectKey(key);
        if (filesystem != null) {
            filesystem.store(object, bytes, mime);
            return;
        }
        try {
            requireSize(bytes.length);
            client.put(object, BodyPublishers.ofByteArray(bytes), uploadHeaders(mime));
        } catch (RuntimeException failure) {
            throw new KycDocumentStorageException("C2C object write did not complete");
        }
    }

    public byte[] read(String key) {
        ensureEnabled();
        String object = objectKey(key);
        if (filesystem != null) return filesystem.read(object);
        try {
            return client.get(object, MAX_BYTES);
        } catch (RuntimeException failure) {
            throw new KycDocumentStorageException("C2C object read did not complete");
        }
    }

    public Map<String, Object> presign(String key, String mime, int bytes) {
        ensureEnabled();
        if (client == null) throw C2cProblem.unavailable("当前存储不支持直传，请使用文件上传");
        requireSize(bytes);
        var headers = new LinkedHashMap<>(uploadHeaders(mime));
        headers.put("content-length", Integer.toString(bytes));
        var signed =
                client.presignPut(
                        objectKey(key), headers, properties.getPresignedUrlExpirySeconds());
        return Map.of(
                "uploadUrl",
                signed.url().toString(),
                "headers",
                headers,
                "expiresAt",
                signed.expiresAt().toString());
    }

    private static Map<String, String> uploadHeaders(String mime) {
        return Map.of("content-type", mime, "if-none-match", "*");
    }

    private static void requireSize(int bytes) {
        Guards.rejectIf(bytes < 1 || bytes > MAX_BYTES, "文件大小无效");
    }

    private String objectKey(String key) {
        if (key == null || !key.matches("c2c/[1-9][0-9]{0,18}/[a-f0-9-]{36}"))
            throw new IllegalArgumentException("文件路径无效");
        return properties.getPrefix() + key.substring(4);
    }

    @Override
    public void close() {
        if (client != null) client.close();
    }
}
