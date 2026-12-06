package com.surprising.gateway.provider.auth.controller;

import static com.surprising.gateway.provider.controller.GatewayControllerSupport.*;

import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.service.*;
import com.surprising.gateway.provider.auth.utils.AuthCodeFormats;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/admin")
public class AdminAuthController {
    private final AdminAuthService adminAuthService;
    private final AdminApprovalService adminApprovalService;
    private final ObjectMapper objectMapper;

    public AdminAuthController(
            AdminAuthService adminAuthService,
            AdminApprovalService adminApprovalService,
            ObjectMapper objectMapper) {
        this.adminAuthService = adminAuthService;
        this.adminApprovalService = adminApprovalService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/users")
    public AdminUserQueryResponse users(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "query", required = false) String query,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(() ->
                adminAuthService.adminUsers(
                        auth,
                        AuthPageRequestBinding.userFilter(query, status),
                        AuthPageRequestBinding.created(limit, cursor, sort)));
    }

    @GetMapping("/users/{userId}")
    public AuthenticatedUser user(
            @RequestHeader("Authorization") String auth, @PathVariable("userId") long userId) {
        return run(
                HttpStatus.NOT_FOUND,
                HttpStatus.FORBIDDEN,
                () -> adminAuthService.adminUser(auth, userId));
    }

    @GetMapping("/sessions")
    public AdminSessionQueryResponse sessions(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "userId", required = false) Long userId,
            @RequestParam(value = "active", required = false) Boolean active,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            AuthPageRequestBinding.sessionUser(userId);
            return adminAuthService.adminSessions(
                    auth, userId, active, AuthPageRequestBinding.created(limit, cursor, sort));
        });
    }

    @GetMapping("/users/{userId}/sessions")
    public AdminSessionQueryResponse userSessions(
            @RequestHeader("Authorization") String auth,
            @PathVariable("userId") long userId,
            @RequestParam(value = "active", required = false) Boolean active,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            adminAuthService.adminUser(auth, userId);
            AuthPageRequestBinding.sessionUser(userId);
            return adminAuthService.adminSessions(
                    auth, userId, active, AuthPageRequestBinding.created(limit, cursor, sort));
        });
    }

    @PostMapping("/sessions/{sessionId}/revoke")
    public AdminSessionRevokeResponse revokeSession(
            @RequestHeader("Authorization") String auth,
            @PathVariable("sessionId") long sessionId,
            @RequestBody(required = false) byte[] body,
            HttpServletRequest req) {
        return run(() -> {
            requireLocalAdminApproval(auth, req, body);
            return adminAuthService.revokeSession(auth, sessionId);
        });
    }

    @PostMapping("/users/{userId}/sessions/revoke")
    public AdminSessionRevokeResponse revokeUserSessions(
            @RequestHeader("Authorization") String auth,
            @PathVariable("userId") long userId,
            @RequestBody(required = false) byte[] body,
            HttpServletRequest req) {
        return run(() -> {
            requireLocalAdminApproval(auth, req, body);
            return adminAuthService.revokeUserSessions(auth, userId);
        });
    }

    @PostMapping("/users/{userId}/status")
    public AuthenticatedUser updateStatus(
            @RequestHeader("Authorization") String auth,
            @PathVariable("userId") long userId,
            @RequestBody byte[] body,
            HttpServletRequest req) {
        return run(() -> {
            var r = readBody(objectMapper, body, AdminUserStatusRequest.class);
            requireLocalAdminApproval(auth, req, body);
            return adminAuthService.updateUserStatus(
                    auth, userId, r.status(), r.reason(), r.frozenUntil());
        });
    }

    @PostMapping("/users/{userId}/roles")
    public AuthenticatedUser replaceRoles(
            @RequestHeader("Authorization") String auth,
            @PathVariable("userId") long userId,
            @RequestBody byte[] body,
            HttpServletRequest req) {
        return run(() -> {
            var roles =
                    AuthRequestBinding.roles(
                            readBody(objectMapper, body, AdminUserRolesRequest.class).roles());
            requireLocalAdminApproval(auth, req, body);
            return adminAuthService.replaceUserRoles(auth, userId, roles);
        });
    }

    @GetMapping("/audit/login-logs")
    public LoginLogQueryResponse loginLogs(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "userId", required = false) Long userId,
            @RequestParam(value = "result", required = false) String result,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(() ->
                adminAuthService.loginLogs(
                        auth,
                        userId,
                        AuditLogRequestBinding.result(result),
                        AuditLogRequestBinding.page(limit, cursor, sort)));
    }

    @GetMapping("/audit/operations")
    public AdminOperationLogQueryResponse operationLogs(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "adminUserId", required = false) Long adminUserId,
            @RequestParam(value = "service", required = false) String service,
            @RequestParam(value = "method", required = false) String method,
            @RequestParam(value = "success", required = false) Boolean success,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            var p =
                    adminApprovalService.operationLogs(
                            auth,
                            adminUserId,
                            AuditLogRequestBinding.service(service),
                            AuditLogRequestBinding.method(method),
                            success,
                            AuditLogRequestBinding.page(limit, cursor, sort));
            return new AdminOperationLogQueryResponse(
                    p.items().size(), p.items(), p.nextCursor(), p.hasMore(), p.sort(), p.limit());
        });
    }

    @GetMapping("/roles")
    public AdminRoleQueryResponse roles(@RequestHeader("Authorization") String auth) {
        return run(() -> adminAuthService.adminRoles(auth));
    }

    @GetMapping("/permissions")
    public AdminPermissionQueryResponse permissions(@RequestHeader("Authorization") String auth) {
        return run(() -> adminAuthService.adminPermissions(auth));
    }

    @GetMapping("/roles/{roleCode}/permissions")
    public AdminRolePermissionsResponse rolePermissions(
            @RequestHeader("Authorization") String auth,
            @PathVariable("roleCode") String roleCode) {
        return run(
                () -> adminAuthService.adminRolePermissions(auth, AuthCodeFormats.role(roleCode)));
    }

    @PostMapping("/roles/{roleCode}/permissions")
    public AdminRolePermissionsResponse replaceRolePermissions(
            @RequestHeader("Authorization") String auth,
            @PathVariable("roleCode") String roleCode,
            @RequestBody byte[] body,
            HttpServletRequest req) {
        return run(() -> {
            var request =
                    AuthRequestBinding.permissions(
                            readBody(objectMapper, body, AdminRolePermissionsRequest.class));
            String normalizedRole = AuthCodeFormats.role(roleCode);
            requireLocalAdminApproval(auth, req, body);
            return adminAuthService.replaceRolePermissions(auth, normalizedRole, request);
        });
    }

    @PostMapping("/approvals")
    public AdminApprovalResponse createApproval(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody AdminApprovalCreateRequest req) {
        return run(
                () -> adminApprovalService.create(auth, AdminApprovalRequestBinding.create(req)));
    }

    @GetMapping("/approvals")
    public AdminApprovalQueryResponse approvals(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "requesterUserId", required = false) Long requesterUserId,
            @RequestParam(value = "approverUserId", required = false) Long approverUserId,
            @RequestParam(value = "service", required = false) String service,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            var p =
                    adminApprovalService.approvals(
                            auth,
                            AuthPageRequestBinding.approvalStatus(status),
                            requesterUserId,
                            approverUserId,
                            AuthPageRequestBinding.approvalService(service),
                            AuthPageRequestBinding.requested(limit, cursor, sort));
            return new AdminApprovalQueryResponse(
                    p.items().size(), p.items(), p.nextCursor(), p.hasMore(), p.sort(), p.limit());
        });
    }

    @PostMapping("/approvals/{approvalId}/approve")
    public AdminApprovalResponse approve(
            @RequestHeader("Authorization") String auth,
            @PathVariable("approvalId") long id,
            @Valid @RequestBody(required = false) AdminApprovalDecisionRequest req) {
        return run(() ->
                adminApprovalService.approve(
                        auth,
                        id,
                        AdminApprovalRequestBinding.decisionReason(
                                req == null ? null : req.reason())));
    }

    @PostMapping("/approvals/{approvalId}/reject")
    public AdminApprovalResponse reject(
            @RequestHeader("Authorization") String auth,
            @PathVariable("approvalId") long id,
            @Valid @RequestBody(required = false) AdminApprovalDecisionRequest req) {
        return run(() ->
                adminApprovalService.reject(
                        auth,
                        id,
                        AdminApprovalRequestBinding.decisionReason(
                                req == null ? null : req.reason())));
    }

    private void requireLocalAdminApproval(String auth, HttpServletRequest req, byte[] body) {
        adminApprovalService.consumeLocalApproval(
                auth,
                "gateway-admin",
                adminMetadata(req, adminApprovalService.approvalHeaderName()),
                body);
    }
}
