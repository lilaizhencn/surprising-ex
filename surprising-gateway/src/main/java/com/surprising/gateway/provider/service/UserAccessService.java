package com.surprising.gateway.provider.service;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.repository.*;
import com.surprising.gateway.provider.auth.service.*;
import com.surprising.gateway.provider.exception.GatewayExceptions.SecurityVerificationRequiredException;
import com.surprising.gateway.provider.model.GatewayModels.*;
import com.surprising.trading.api.utils.Guards;
import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 聚合本人安全验证、访问限制和会话撤销；本页封禁集合仅为响应派生值，不保存第二份账户状态。 */
@Service
public class UserAccessService {
    private final LoginSessionRepository sessions;
    private final GatewayLoginLogRepository logins;
    private final GatewayUserAccessBlockRepository blocks;
    private final SensitiveActionVerificationService verification;
    private final UserSecurityService security;
    private final IpLocationService ipLocationService;

    public UserAccessService(
            LoginSessionRepository sessions,
            GatewayLoginLogRepository logins,
            GatewayUserAccessBlockRepository blocks,
            SensitiveActionVerificationService verification,
            UserSecurityService security) {
        this(sessions, logins, blocks, verification, security, null);
    }

    @Autowired
    public UserAccessService(
            LoginSessionRepository sessions,
            GatewayLoginLogRepository logins,
            GatewayUserAccessBlockRepository blocks,
            SensitiveActionVerificationService verification,
            UserSecurityService security,
            IpLocationService ipLocationService) {
        this.sessions = sessions;
        this.logins = logins;
        this.blocks = blocks;
        this.verification = verification;
        this.security = security;
        this.ipLocationService = ipLocationService;
    }

    @Transactional(readOnly = true)
    public List<UserDeviceStatus> devices(JwtPrincipal actor, int limit, int offset) {
        String currentDevice =
                sessions.deviceIdForSession(actor.userId(), actor.sessionId()).orElse(null);
        var devices = sessions.devices(actor.userId(), limit, offset);
        var blocked =
                blocks.activeValues(
                        actor.userId(),
                        "DEVICE",
                        devices.stream()
                                .map(LoginSessionRepository.DeviceView::deviceId)
                                .filter(Objects::nonNull)
                                .toList());
        Map<String, String> locations =
                ipLocationService == null
                        ? Map.of()
                        : ipLocationService.lookupAll(
                                devices.stream()
                                        .map(LoginSessionRepository.DeviceView::ipAddress)
                                        .filter(Objects::nonNull)
                                        .toList());
        return devices.stream()
                .map(device ->
                        new UserDeviceStatus(
                                device.sessionId(),
                                device.deviceId(),
                                device.userAgent(),
                                device.ipAddress(),
                                device.ipAddress() == null ? null : locations.get(device.ipAddress()),
                                device.lastSeen(),
                                device.active(),
                                device.deviceId() == null
                                        ? device.sessionId() == actor.sessionId()
                                        : device.deviceId().equals(currentDevice),
                                device.deviceId() != null && blocked.contains(device.deviceId())))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<UserIpStatus> ips(long userId, int limit, int offset) {
        var ips = logins.knownIps(userId, limit, offset);
        var blocked =
                blocks.activeValues(
                        userId,
                        "IP",
                        ips.stream().map(GatewayLoginLogRepository.KnownIp::ipAddress).toList());
        Map<String, String> locations =
                ipLocationService == null
                        ? Map.of()
                        : ipLocationService.lookupAll(
                                ips.stream()
                                        .map(GatewayLoginLogRepository.KnownIp::ipAddress)
                                        .filter(Objects::nonNull)
                                        .toList());
        return ips.stream()
                .map(ip ->
                        new UserIpStatus(
                                ip.ipAddress(),
                                locations.get(ip.ipAddress()),
                                ip.loginCount(),
                                ip.lastSeen(),
                                blocked.contains(ip.ipAddress())))
                .toList();
    }

    public AdminSessionRevokeResponse revokeDevice(long userId, String deviceId) {
        Instant now = Instant.now();
        return new AdminSessionRevokeResponse(
                sessions.revokeActiveForDevice(userId, deviceId, now), now);
    }

    @Transactional(noRollbackFor = SecurityVerificationRequiredException.class)
    public void blockDevice(
            JwtPrincipal actor, String deviceId, String emailCode, String totpCode) {
        Guards.rejectIf(
                deviceId.equals(
                        sessions.deviceIdForSession(actor.userId(), actor.sessionId())
                                .orElse(null)),
                "cannot block the current device");
        Instant now = Instant.now();
        requireVerification(actor.userId(), "SECURITY_SETTINGS", emailCode, totpCode, now);
        blocks.block(actor.userId(), "DEVICE", deviceId, now);
        sessions.revokeActiveForDevice(actor.userId(), deviceId, now);
    }

    @Transactional(noRollbackFor = SecurityVerificationRequiredException.class)
    public void unblockDevice(long userId, String deviceId, String emailCode, String totpCode) {
        Instant now = Instant.now();
        requireVerification(userId, "SECURITY_SETTINGS", emailCode, totpCode, now);
        blocks.unblock(userId, "DEVICE", deviceId, now);
    }

    @Transactional(noRollbackFor = SecurityVerificationRequiredException.class)
    public void blockIp(
            long userId, String ipAddress, String currentIp, String emailCode, String totpCode) {
        Guards.rejectIf(
                InetAddress.ofLiteral(ipAddress).equals(InetAddress.ofLiteral(currentIp)),
                "cannot block the current IP");
        Instant now = Instant.now();
        requireVerification(userId, "SECURITY_SETTINGS", emailCode, totpCode, now);
        blocks.block(userId, "IP", ipAddress, now);
        sessions.revokeActiveForIp(userId, ipAddress, now);
    }

    @Transactional(noRollbackFor = SecurityVerificationRequiredException.class)
    public void unblockIp(long userId, String ipAddress, String emailCode, String totpCode) {
        Instant now = Instant.now();
        requireVerification(userId, "SECURITY_SETTINGS", emailCode, totpCode, now);
        blocks.unblock(userId, "IP", ipAddress, now);
    }

    @Transactional(noRollbackFor = SecurityVerificationRequiredException.class)
    public void changePassword(
            long userId,
            String currentPassword,
            String newPassword,
            String emailCode,
            String totpCode) {
        security.requireCurrentPassword(userId, currentPassword);
        requireVerification(userId, "CHANGE_PASSWORD", emailCode, totpCode, Instant.now());
        security.updatePassword(userId, newPassword);
    }

    @Transactional(noRollbackFor = SecurityVerificationRequiredException.class)
    public UserSecurityService.Scene updateScene(
            long userId, String sceneCode, boolean enabled, String emailCode, String totpCode) {
        requireVerification(userId, "SECURITY_SETTINGS", emailCode, totpCode, Instant.now());
        return security.updateScene(userId, sceneCode, enabled, totpCode);
    }

    private void requireVerification(
            long userId, String scene, String emailCode, String totpCode, Instant now) {
        if (!verification.verify(userId, scene, emailCode, totpCode, now))
            throw new SecurityVerificationRequiredException();
    }
}
