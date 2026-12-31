package com.surprising.gateway.provider.auth.service;

import com.surprising.gateway.provider.auth.exception.ApiKeyAccessBlockedException;
import com.surprising.gateway.provider.auth.model.ApiKeyModels.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.repository.GatewayApiKeyRepository;
import com.surprising.gateway.provider.auth.utils.*;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class GatewayApiKeyService {
    private final GatewayApiKeyRepository repository;
    private final AuthService authService;
    private final TotpService totpService;
    private final SensitiveActionVerificationService verificationService;
    private final ClientIpResolver clientIpResolver;
    private final com.surprising.gateway.provider.auth.support.AuthClientMetadataBinding
            currentClient;
    private final com.surprising.gateway.provider.auth.state.AuthState authState;
    private com.surprising.gateway.provider.subaccount.repository.SubAccountRepository
            subAccountRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSubAccountRepository(
            com.surprising.gateway.provider.subaccount.repository.SubAccountRepository
                    subAccountRepository) {
        this.subAccountRepository = subAccountRepository;
    }

    public GatewayApiKeyService(
            GatewayApiKeyRepository repository,
            AuthService authService,
            TotpService totpService,
            SensitiveActionVerificationService verificationService,
            com.surprising.gateway.provider.config.GatewayProperties properties,
            com.surprising.gateway.provider.auth.support.AuthClientMetadataBinding currentClient,
            com.surprising.gateway.provider.auth.state.AuthState authState) {
        this.authState = authState;
        this.repository = repository;
        this.authService = authService;
        this.totpService = totpService;
        this.verificationService = verificationService;
        this.clientIpResolver = new ClientIpResolver(properties);
        this.currentClient = currentClient;
    }

    public CreatedApiKey create(
            String authorization,
            String label,
            String permissions,
            String ipAllowlist,
            String emailCode,
            String totpCode,
            String requestIp) {
        return create(
                authorization,
                label,
                permissions,
                ipAllowlist,
                null,
                emailCode,
                totpCode,
                requestIp);
    }

    public CreatedApiKey create(
            String authorization,
            String label,
            String permissions,
            String ipAllowlist,
            Long subUserId,
            String emailCode,
            String totpCode,
            String requestIp) {
        requireWriteIp(permissions, ipAllowlist);
        JwtPrincipal principal = authService.authenticateBearer(authorization);
        requireSecurity(principal.userId(), emailCode, totpCode);
        long targetUserId = principal.userId();
        if (subUserId != null) {
            requireSubAccountKeyPermissions(principal.userId(), subUserId, permissions);
            targetUserId = subUserId;
        }
        String apiKey = "sx_" + randomToken(24);
        String secret = randomToken(32);
        GatewayApiKeyRepository.ApiKeyRecord record =
                repository.create(
                        UUID.randomUUID(),
                        targetUserId,
                        apiKey,
                        totpService.encryptSecret(secret),
                        label,
                        permissions,
                        ipAllowlist,
                        Instant.now());
        return new CreatedApiKey(view(record), secret);
    }

    public List<ApiKeyView> list(String authorization) {
        JwtPrincipal principal = authService.authenticateBearer(authorization);
        List<Long> ownerIds = managedUserIds(principal.userId());
        List<GatewayApiKeyRepository.ApiKeyRecord> rows =
                ownerIds.size() == 1
                        ? repository.list(principal.userId())
                        : repository.listForUsers(ownerIds);
        return rows.stream().map(this::view).toList();
    }

    public void revoke(
            String authorization,
            String apiKey,
            String emailCode,
            String totpCode,
            String requestIp) {
        JwtPrincipal principal = authService.authenticateBearer(authorization);
        requireSecurity(principal.userId(), emailCode, totpCode);
        List<Long> ownerIds = managedUserIds(principal.userId());
        boolean ok =
                ownerIds.size() == 1
                        ? repository.revoke(principal.userId(), apiKey, Instant.now())
                        : repository.revokeForUsers(ownerIds, apiKey, Instant.now());
        Guards.rejectIf(!ok, "active api key not found");
    }

    public void update(
            String authorization,
            String apiKey,
            String label,
            String permissions,
            String ipAllowlist,
            String emailCode,
            String totpCode,
            String requestIp) {
        requireWriteIp(permissions, ipAllowlist);
        JwtPrincipal principal = authService.authenticateBearer(authorization);
        requireSecurity(principal.userId(), emailCode, totpCode);
        List<Long> ownerIds = managedUserIds(principal.userId());
        var existing =
                repository
                        .findActiveForUsers(ownerIds, apiKey)
                        .orElseThrow(
                                () -> new IllegalArgumentException("active api key not found"));
        if (existing.userId() != principal.userId()) {
            requireSubAccountKeyPermissions(principal.userId(), existing.userId(), permissions);
        }
        boolean ok =
                ownerIds.size() == 1
                        ? repository.update(
                                principal.userId(), apiKey, label, permissions, ipAllowlist)
                        : repository.updateForUsers(
                                ownerIds, apiKey, label, permissions, ipAllowlist);
        Guards.rejectIf(!ok, "active api key not found");
    }

    private void requireSubAccountKeyPermissions(
            long parentUserId, long subUserId, String permissions) {
        Guards.requireNonNull(subAccountRepository, "sub-account service is unavailable");
        var relation =
                subAccountRepository
                        .findRelation(parentUserId, subUserId)
                        .orElseThrow(
                                () -> new IllegalArgumentException("active sub-account not found"));
        Guards.rejectIf(!"ACTIVE".equalsIgnoreCase(relation.status()), "sub-account is not active");
        var scopes = Set.of(permissions.split(","));
        Guards.rejectIf(
                scopes.contains("WITHDRAW"),
                "sub-account API keys cannot grant WITHDRAW permission");
        Guards.rejectIf(
                "READONLY".equalsIgnoreCase(relation.permissions())
                        && (scopes.contains("TRADE") || scopes.contains("WITHDRAW")),
                "sub-account is read-only");
    }

    private List<Long> managedUserIds(long parentUserId) {
        if (subAccountRepository == null) return List.of(parentUserId);
        var subs = subAccountRepository.listByParent(parentUserId);
        if (subs.isEmpty()) return List.of(parentUserId);
        var ids = new java.util.ArrayList<Long>(subs.size() + 1);
        ids.add(parentUserId);
        for (var sub : subs) ids.add(sub.subUserId());
        return ids;
    }

    public long authenticate(ApiKeyAuthenticationRequest request, String requiredPermission) {
        var record = requireAccess(request.apiKey(), request.ipAddress(), requiredPermission);
        long now = System.currentTimeMillis();
        long window = request.recvWindow();
        Guards.rejectIf(
                window < 1
                        || window > 60_000
                        || request.timestamp() < now - window
                        || request.timestamp() > now + window,
                "request timestamp is outside recvWindow");
        String expected =
                sign(totpService.decryptSecret(record.secretCiphertext()), request.canonical());
        Guards.rejectIf(
                !com.surprising.gateway.provider.support.Sha256Digests.constantTimeEquals(
                        expected, request.signature().toLowerCase(Locale.ROOT)),
                "invalid api signature");
        currentClient.authenticated(record.userId(), record.apiKey());
        return record.userId();
    }

    /**
     * Recheck the stored key and current account/IP/scopes; an established socket does not retain
     * grants.
     */
    public long requireWebSocketAccess(String apiKey, String ipAddress) {
        return requireAccess(apiKey, ipAddress, "READ").userId();
    }

    /** 请求路径：只读 Valkey 里的 API Key 和用户状态，不访问 Postgres；Valkey 里没有就是无效 Key。 */
    private com.surprising.gateway.provider.auth.state.ApiKeyState requireAccess(
            String apiKey, String ipAddress, String permission) {
        var record = authState.apiKey(apiKey);
        Guards.requireNonNull(record, "invalid api key");
        try {
            authService.requireApiKeyAccess(record.userId(), ipAddress, permission);
            requireIpAllowlist(record.ipAllowlist(), ipAddress);
            requirePermission(record.permissions(), permission);
            requireWriteIp(record.permissions(), record.ipAllowlist());
        } catch (IllegalStateException | IllegalArgumentException ex) {
            throw new ApiKeyAccessBlockedException(ex.getMessage(), ex);
        }
        return record;
    }

    public String sign(String secret, String canonicalQuery) {
        return com.surprising.gateway.provider.support.Sha256Digests.hmacSha256Hex(
                secret, canonicalQuery);
    }

    private void requireSecurity(long userId, String emailCode, String totpCode) {
        Guards.rejectIf(
                !verificationService.verify(
                        userId, "SECURITY_SETTINGS", emailCode, totpCode, Instant.now()),
                "security verification is required or invalid");
    }

    private ApiKeyView view(GatewayApiKeyRepository.ApiKeyRecord record) {
        return new ApiKeyView(
                record.apiKey(),
                record.label(),
                record.permissions(),
                record.status(),
                splitIpAllowlist(record.ipAllowlist()),
                record.createdAt(),
                null,
                record.revokedAt(),
                record.userId());
    }

    private List<String> splitIpAllowlist(String value) {
        if (Guards.isBlank(value)) {
            return List.of();
        }
        return List.of(value.split(","));
    }

    private void requireIpAllowlist(String value, String remoteAddress) {
        if (Guards.isBlank(value)) {
            return;
        }
        Guards.rejectIf(
                Guards.isBlank(remoteAddress)
                        || !clientIpResolver.isAllowed(remoteAddress, splitIpAllowlist(value)),
                "api key IP address is not allowed");
    }

    private static void requireWriteIp(String permissions, String ipAllowlist) {
        var scopes = Set.of(permissions.split(","));
        Guards.rejectIf(
                (scopes.contains("TRADE") || scopes.contains("WITHDRAW"))
                        && (Guards.isBlank(ipAllowlist)),
                "IP allowlist is required for TRADE or WITHDRAW permission");
        if (scopes.contains("TRADE") || scopes.contains("WITHDRAW")) {
            for (String rule : ipAllowlist.split(",")) {
                int slash = rule.indexOf('/');
                Guards.rejectIf(
                        slash >= 0 && Integer.parseInt(rule.substring(slash + 1)) == 0,
                        "TRADE or WITHDRAW permission cannot use an unrestricted CIDR range");
            }
        }
    }

    private void requirePermission(String permissions, String required) {
        if (Guards.isBlank(required)) return;
        Set<String> values = Set.of(permissions.split(","));
        Guards.rejectIf(
                !values.contains(required.toUpperCase(Locale.ROOT)),
                "api key permission is insufficient");
    }

    private String randomToken(int bytes) {
        byte[] value = new byte[bytes];
        AuthCodeFormats.SECURE_RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
}
