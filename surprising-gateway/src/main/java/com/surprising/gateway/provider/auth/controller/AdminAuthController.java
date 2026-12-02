package com.surprising.gateway.provider.auth.controller;

import static com.surprising.gateway.provider.controller.GatewayControllerSupport.adminMetadata;
import static com.surprising.gateway.provider.controller.GatewayControllerSupport.readBody;
import static com.surprising.gateway.provider.controller.GatewayControllerSupport.run;

import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.service.AdminApprovalService;
import com.surprising.gateway.provider.auth.service.AdminAuthService;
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

    public AdminAuthController(AdminAuthService adminAuthService,
                               AdminApprovalService adminApprovalService,
                               ObjectMapper objectMapper) {
        this.adminAuthService = adminAuthService;
        this.adminApprovalService = adminApprovalService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/users")
    public AdminUserQueryResponse users(@RequestHeader("Authorization") String authorization,
                                        @RequestParam(value = "query", required = false) String query,
                                        @RequestParam(value = "status", required = false) String status,
                                        @RequestParam(value = "limit", defaultValue = "100") int limit,
                                        @RequestParam(value = "cursor", required = false) String cursor,
                                        @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> adminAuthService.adminUsers(authorization, AuthPageRequestBinding.userFilter(query, status),
                AuthPageRequestBinding.created(limit, cursor, sort)));
    }

    @GetMapping("/users/{userId}")
    public AuthenticatedUser user(@RequestHeader("Authorization") String authorization,
                                  @PathVariable("userId") long userId) {
        return run(HttpStatus.NOT_FOUND, HttpStatus.FORBIDDEN, () -> adminAuthService.adminUser(authorization, userId));
    }

    @GetMapping("/sessions")
    public AdminSessionQueryResponse sessions(@RequestHeader("Authorization") String authorization,
                                              @RequestParam(value = "userId", required = false) Long userId,
                                              @RequestParam(value = "active", required = false) Boolean active,
                                              @RequestParam(value = "limit", defaultValue = "100") int limit,
                                              @RequestParam(value = "cursor", required = false) String cursor,
                                              @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            AuthPageRequestBinding.sessionUser(userId);
            return adminAuthService.adminSessions(authorization, userId, active,
                    AuthPageRequestBinding.created(limit, cursor, sort));
        });
    }

    @GetMapping("/users/{userId}/sessions")
    public AdminSessionQueryResponse userSessions(@RequestHeader("Authorization") String authorization,
                                                  @PathVariable("userId") long userId,
                                                  @RequestParam(value = "active", required = false) Boolean active,
                                                  @RequestParam(value = "limit", defaultValue = "100") int limit,
                                                  @RequestParam(value = "cursor", required = false) String cursor,
                                                  @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            adminAuthService.adminUser(authorization, userId);
            AuthPageRequestBinding.sessionUser(userId);
            return adminAuthService.adminSessions(authorization, userId, active,
                    AuthPageRequestBinding.created(limit, cursor, sort));
        });
    }

    @PostMapping("/sessions/{sessionId}/revoke")
    public AdminSessionRevokeResponse revokeSession(@RequestHeader("Authorization") String authorization,
                                                    @PathVariable("sessionId") long sessionId,
                                                    @RequestBody(required = false) byte[] body,
                                                    HttpServletRequest httpRequest) {
        return run(() -> {
            requireLocalAdminApproval(authorization, httpRequest, body);
            return adminAuthService.revokeSession(authorization, sessionId);
        });
    }

    @PostMapping("/users/{userId}/sessions/revoke")
    public AdminSessionRevokeResponse revokeUserSessions(@RequestHeader("Authorization") String authorization,
                                                         @PathVariable("userId") long userId,
                                                         @RequestBody(required = false) byte[] body,
                                                         HttpServletRequest httpRequest) {
        return run(() -> {
            requireLocalAdminApproval(authorization, httpRequest, body);
            return adminAuthService.revokeUserSessions(authorization, userId);
        });
    }

    @PostMapping("/users/{userId}/status")
    public AuthenticatedUser updateStatus(@RequestHeader("Authorization") String authorization,
                                          @PathVariable("userId") long userId,
                                          @RequestBody byte[] body,
                                          HttpServletRequest httpRequest) {
        return run(() -> {
            AdminUserStatusRequest request = readBody(objectMapper, body, AdminUserStatusRequest.class);
            requireLocalAdminApproval(authorization, httpRequest, body);
            return adminAuthService.updateUserStatus(authorization, userId, request.status(),
                    request.reason(), request.frozenUntil());
        });
    }

    @PostMapping("/users/{userId}/roles")
    public AuthenticatedUser replaceRoles(@RequestHeader("Authorization") String authorization,
                                          @PathVariable("userId") long userId,
                                          @RequestBody byte[] body,
                                          HttpServletRequest httpRequest) {
        return run(() -> {
            AdminUserRolesRequest request = readBody(objectMapper, body, AdminUserRolesRequest.class);
            var roles = AuthRequestBinding.roles(request.roles());
            requireLocalAdminApproval(authorization, httpRequest, body);
            return adminAuthService.replaceUserRoles(authorization, userId, roles);
        });
    }

    @GetMapping("/audit/login-logs")
    public LoginLogQueryResponse loginLogs(@RequestHeader("Authorization") String authorization,
                                           @RequestParam(value = "userId", required = false) Long userId,
                                           @RequestParam(value = "result", required = false) String result,
                                           @RequestParam(value = "limit", defaultValue = "100") int limit,
                                           @RequestParam(value = "cursor", required = false) String cursor,
                                           @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> adminAuthService.loginLogs(authorization, userId, AuditLogRequestBinding.result(result),
                AuditLogRequestBinding.page(limit, cursor, sort)));
    }

    @GetMapping("/audit/operations")
    public AdminOperationLogQueryResponse operationLogs(@RequestHeader("Authorization") String authorization,
                                                        @RequestParam(value = "adminUserId", required = false) Long adminUserId,
                                                        @RequestParam(value = "service", required = false) String service,
                                                        @RequestParam(value = "method", required = false) String method,
                                                        @RequestParam(value = "success", required = false) Boolean success,
                                                        @RequestParam(value = "limit", defaultValue = "100") int limit,
                                                        @RequestParam(value = "cursor", required = false) String cursor,
                                                        @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            var page = adminApprovalService.operationLogs(
                    authorization, adminUserId, AuditLogRequestBinding.service(service),
                    AuditLogRequestBinding.method(method), success, AuditLogRequestBinding.page(limit, cursor, sort));
            return new AdminOperationLogQueryResponse(page.items().size(), page.items(),
                    page.nextCursor(), page.hasMore(), page.sort(), page.limit());
        });
    }

    @GetMapping("/roles")
    public AdminRoleQueryResponse roles(@RequestHeader("Authorization") String authorization) {
        return run(() -> adminAuthService.adminRoles(authorization));
    }

    @GetMapping("/permissions")
    public AdminPermissionQueryResponse permissions(@RequestHeader("Authorization") String authorization) {
        return run(() -> adminAuthService.adminPermissions(authorization));
    }

    @GetMapping("/roles/{roleCode}/permissions")
    public AdminRolePermissionsResponse rolePermissions(@RequestHeader("Authorization") String authorization,
                                                        @PathVariable("roleCode") String roleCode) {
        return run(() -> adminAuthService.adminRolePermissions(authorization, AuthCodeFormats.role(roleCode)));
    }

    @PostMapping("/roles/{roleCode}/permissions")
    public AdminRolePermissionsResponse replaceRolePermissions(@RequestHeader("Authorization") String authorization,
                                                               @PathVariable("roleCode") String roleCode,
                                                               @RequestBody byte[] body,
                                                               HttpServletRequest httpRequest) {
        return run(() -> {
            AdminRolePermissionsRequest request = AuthRequestBinding.permissions(
                    readBody(objectMapper, body, AdminRolePermissionsRequest.class));
            String normalizedRole = AuthCodeFormats.role(roleCode);
            requireLocalAdminApproval(authorization, httpRequest, body);
            return adminAuthService.replaceRolePermissions(authorization, normalizedRole, request);
        });
    }

    @PostMapping("/approvals")
    public AdminApprovalResponse createApproval(@RequestHeader("Authorization") String authorization,
                                                @Valid @RequestBody AdminApprovalCreateRequest request) {
        return run(() -> adminApprovalService.create(authorization, AdminApprovalRequestBinding.create(request)));
    }

    @GetMapping("/approvals")
    public AdminApprovalQueryResponse approvals(@RequestHeader("Authorization") String authorization,
                                                @RequestParam(value = "status", required = false) String status,
                                                @RequestParam(value = "requesterUserId", required = false) Long requesterUserId,
                                                @RequestParam(value = "approverUserId", required = false) Long approverUserId,
                                                @RequestParam(value = "service", required = false) String service,
                                                @RequestParam(value = "limit", defaultValue = "100") int limit,
                                                @RequestParam(value = "cursor", required = false) String cursor,
                                                @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            var page = adminApprovalService.approvals(
                    authorization, AuthPageRequestBinding.approvalStatus(status), requesterUserId, approverUserId,
                    AuthPageRequestBinding.approvalService(service), AuthPageRequestBinding.requested(limit, cursor, sort));
            return new AdminApprovalQueryResponse(page.items().size(), page.items(),
                    page.nextCursor(), page.hasMore(), page.sort(), page.limit());
        });
    }

    @PostMapping("/approvals/{approvalId}/approve")
    public AdminApprovalResponse approve(@RequestHeader("Authorization") String authorization,
                                         @PathVariable("approvalId") long approvalId,
                                         @Valid @RequestBody(required = false) AdminApprovalDecisionRequest request) {
        return run(() -> adminApprovalService.approve(
                authorization, approvalId, AdminApprovalRequestBinding.decisionReason(request == null ? null : request.reason())));
    }

    @PostMapping("/approvals/{approvalId}/reject")
    public AdminApprovalResponse reject(@RequestHeader("Authorization") String authorization,
                                        @PathVariable("approvalId") long approvalId,
                                        @Valid @RequestBody(required = false) AdminApprovalDecisionRequest request) {
        return run(() -> adminApprovalService.reject(
                authorization, approvalId, AdminApprovalRequestBinding.decisionReason(request == null ? null : request.reason())));
    }

    private void requireLocalAdminApproval(String authorization, HttpServletRequest request, byte[] body) {
        adminApprovalService.consumeLocalApproval(
                authorization,
                "gateway-admin",
                adminMetadata(request, adminApprovalService.approvalHeaderName()),
                body);
    }
}
