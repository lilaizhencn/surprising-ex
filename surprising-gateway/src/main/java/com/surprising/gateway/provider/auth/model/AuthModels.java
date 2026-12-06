package com.surprising.gateway.provider.auth.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.surprising.trading.api.utils.AdminCursorPage.Cursor;
import jakarta.validation.constraints.*;
import java.time.*;
import java.util.List;

public final class AuthModels {
    private AuthModels() {}

    /** Controller 已绑定的创建审批命令，不包含身份、有效期或持久化状态。 */
    public record AdminApprovalCommand(
            String service,
            String httpMethod,
            String requestPath,
            String queryString,
            String requestBodySha256,
            String reason) {}

    public record AdminApprovalCreateRequest(
            @NotBlank String service,
            @NotBlank String httpMethod,
            @NotBlank String requestPath,
            String queryString,
            String requestBodySha256,
            @NotBlank @Size(max = 1000) String reason) {}

    public record AdminApprovalDecisionRequest(@Size(max = 1000) String reason) {}

    public record AdminApprovalQueryResponse(
            int count,
            List<AdminApprovalResponse> approvals,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    /** HTTP 绑定结果；格式错误保留为事实，由业务开关决定是否要求审批，不保留原始 Header。 */
    public record AdminApprovalReference(Long value, boolean supplied, boolean canonicalPositive) {}

    public record AdminApprovalResponse(
            long approvalId,
            long requesterUserId,
            String requesterUsername,
            Long approverUserId,
            String approverUsername,
            String service,
            String httpMethod,
            String requestPath,
            String queryString,
            String requestBodySha256,
            String reason,
            String decisionReason,
            String status,
            Instant requestedAt,
            Instant expiresAt,
            Instant decidedAt,
            Instant consumedAt) {}

    public record AdminMfaEnrollmentResponse(
            boolean enabled, String secret, String otpauthUri, Instant generatedAt) {}

    public record AdminMfaStatusResponse(boolean enabled, Instant verifiedAt) {}

    public record AdminMfaVerificationRequest(@NotBlank String totpCode) {}

    public record AdminOperationLogQueryResponse(
            int count,
            List<AdminOperationLogResponse> logs,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record AdminOperationLogResponse(
            long operationId,
            Long adminUserId,
            String adminUsername,
            List<String> adminRoles,
            String service,
            String httpMethod,
            String requestPath,
            String queryString,
            String targetUri,
            String requestBodySha256,
            Integer responseStatus,
            Long durationMs,
            boolean success,
            String errorMessage,
            String userAgent,
            String ipAddress,
            Instant createdAt) {}

    /** 后台操作的原生审计事实；协议元数据由入口提供。 */
    public record AdminOperationRecord(
            Long adminUserId,
            String adminUsername,
            List<String> adminRoles,
            String service,
            String httpMethod,
            String requestPath,
            String queryString,
            String targetUri,
            String requestBodySha256,
            Integer responseStatus,
            Long durationMs,
            boolean success,
            String errorMessage,
            String userAgent,
            String ipAddress,
            Instant createdAt) {}

    public record AdminPermissionQueryResponse(
            int count, List<AdminPermissionResponse> permissions) {}

    public record AdminPermissionResponse(
            String permissionCode, String permissionName, String description, Instant createdAt) {}

    /** Controller 绑定的审批引用与完整请求身份，正文单独按原始字节匹配。 */
    public record AdminRequestMetadata(
            AdminApprovalReference approval,
            String method,
            String requestUri,
            String queryString) {}

    public record AdminRolePermissionsRequest(List<@NotBlank String> permissions) {}

    public record AdminRolePermissionsResponse(String roleCode, List<String> permissions) {}

    public record AdminRoleQueryResponse(int count, List<AdminRoleResponse> roles) {}

    public record AdminRoleResponse(
            String roleCode, String roleName, int permissionCount, Instant createdAt) {}

    public record AdminSessionQueryResponse(
            int count,
            List<AdminSessionResponse> sessions,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record AdminSessionResponse(
            long sessionId,
            long userId,
            boolean active,
            Instant expiresAt,
            Instant revokedAt,
            String userAgent,
            String ipAddress,
            String deviceId,
            Instant createdAt,
            Instant updatedAt) {
        public AdminSessionResponse(
                long sessionId,
                long userId,
                boolean active,
                Instant expiresAt,
                Instant revokedAt,
                String userAgent,
                String ipAddress,
                Instant createdAt,
                Instant updatedAt) {
            this(
                    sessionId, userId, active, expiresAt, revokedAt, userAgent, ipAddress, null,
                    createdAt, updatedAt);
        }
    }

    public record AdminSessionRevokeResponse(int revoked, Instant revokedAt) {}

    public record AdminUserQueryResponse(
            int count,
            List<AuthenticatedUser> users,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record AdminUserRolesRequest(List<@NotBlank String> roles) {}

    public record AdminUserStatusRequest(
            @NotBlank String status, String reason, Instant frozenUntil) {}

    public record AmlCase(
            long caseId,
            long userId,
            String status,
            int riskScore,
            String source,
            String summary,
            Long assignedAdminUserId,
            Long createdByUserId,
            Long reviewedByUserId,
            Instant reviewedAt,
            Instant closedAt,
            Instant createdAt,
            Instant updatedAt) {}

    public record AmlCaseCreateRequest(
            String status,
            Integer riskScore,
            String source,
            String summary,
            Long assignedAdminUserId) {}

    public record AmlCaseStatusUpdateRequest(String status, Integer riskScore) {}

    /** HTTP绑定后的精确时间戳、窗口与原始签名载荷；不携带Servlet请求。 */
    public record ApiKeyAuthenticationRequest(
            String apiKey,
            String ipAddress,
            long timestamp,
            long recvWindow,
            String signature,
            String canonical) {}

    public record AuthChallenge(
            long challengeId,
            long userId,
            String purpose,
            String channel,
            String destination,
            String codeHash,
            Instant expiresAt,
            int attempts,
            Instant consumedAt) {}

    /** HTTP入口完成绑定的客户端事实，不携带Servlet请求或可变请求上下文。 */
    public record AuthClientMetadata(
            String userAgent,
            String ipAddress,
            String deviceId,
            java.util.List<com.surprising.gateway.provider.legal.model.LegalModels.Acceptance>
                    acknowledgements,
            boolean administrativeClient) {
        public AuthClientMetadata {
            acknowledgements = java.util.List.copyOf(acknowledgements);
        }
    }

    /** HTTP绑定后的原生分页；排序只表示业务字段/方向，不包含SQL列名。 */
    public record AuthPageQuery(int limit, Cursor after, Order order) {
        public enum Order {
            CREATED_DESC("createdAt", true),
            CREATED_ASC("createdAt", false),
            UPDATED_DESC("updatedAt", true),
            UPDATED_ASC("updatedAt", false),
            REQUESTED_DESC("requestedAt", true),
            REQUESTED_ASC("requestedAt", false);
            private final String field;
            private final boolean descending;

            Order(String field, boolean descending) {
                this.field = field;
                this.descending = descending;
            }

            public String field() {
                return field;
            }

            public boolean descending() {
                return descending;
            }

            public String token() {
                return field + (descending ? ".desc" : ".asc");
            }
        }
    }

    /** 登录结果：accessToken 是登录令牌（JWT），有效性由 Valkey 会话决定；浏览器登录时令牌只放在 Cookie 里，body 里为空。 */
    public record AuthResponse(
            AuthenticatedUser user,
            String accessToken,
            Instant sessionExpiresAt,
            boolean requiresEmailVerification,
            boolean browserSession,
            OperatingAccount operatingAccount)
            implements LoginResult {
        public AuthResponse(AuthenticatedUser user, String accessToken, Instant sessionExpiresAt) {
            this(user, accessToken, sessionExpiresAt, false, false, null);
        }
    }

    public record AuthenticatedUser(
            long userId,
            String username,
            String email,
            String status,
            List<String> roles,
            Instant createdAt,
            String displayName,
            String statusReason,
            Instant frozenUntil) {
        public AuthenticatedUser(
                long userId,
                String username,
                String email,
                String status,
                List<String> roles,
                Instant createdAt) {
            this(userId, username, email, status, roles, createdAt, null, null, null);
        }

        public AuthenticatedUser(
                long userId,
                String username,
                String email,
                String status,
                List<String> roles,
                Instant createdAt,
                String displayName) {
            this(userId, username, email, status, roles, createdAt, displayName, null, null);
        }
    }

    public record ChangePasswordRequest(
            @NotBlank String currentPassword,
            @NotBlank @Size(min = 8, max = 128) String newPassword,
            @Size(min = 6, max = 6) String emailCode,
            @Size(min = 6, max = 6) String totpCode) {}

    public record ComplianceUserSummary(
            long userId,
            String username,
            String userStatus,
            String kycLevel,
            String kycStatus,
            String country,
            int activeRiskTags,
            int openAmlCases,
            Instant updatedAt) {}

    /** 已绑定的创建时间/long主键分页坐标，不携带HTTP游标文本或SQL列名。 */
    public record CreatedAtPageQuery(int limit, Cursor after, boolean descending) {}

    public record CursorPage<T>(
            List<T> items, String nextCursor, boolean hasMore, String sort, int limit) {}

    public record EmailVerificationRequest(
            @NotBlank @Size(max = 254) String email,
            @NotBlank @Size(min = 6, max = 6) String code) {}

    public record JwtPrincipal(
            long userId,
            String username,
            String status,
            List<String> roles,
            Instant expiresAt,
            long sessionId,
            long operatingUserId) {
        public JwtPrincipal {
            if (operatingUserId <= 0) operatingUserId = userId;
        }

        public JwtPrincipal(
                long userId,
                String username,
                String status,
                List<String> roles,
                Instant expiresAt) {
            this(userId, username, status, roles, expiresAt, 0L, userId);
        }

        public JwtPrincipal(
                long userId,
                String username,
                String status,
                List<String> roles,
                Instant expiresAt,
                long sessionId) {
            this(userId, username, status, roles, expiresAt, sessionId, userId);
        }
    }

    public record KycDocument(
            long documentId,
            long userId,
            String documentType,
            String originalFilename,
            String contentType,
            long fileSize,
            String sha256,
            String status,
            Instant createdAt,
            Instant deletedAt) {}

    public record KycProfile(
            long userId,
            String kycLevel,
            String status,
            String country,
            String documentType,
            String provider,
            String providerReference,
            Long reviewedByUserId,
            Instant reviewedAt,
            String rejectionReason,
            Instant expiresAt,
            Instant createdAt,
            Instant updatedAt,
            String applicantType,
            String submittedDocuments,
            String faceVerificationStatus) {
        public KycProfile(
                long userId,
                String kycLevel,
                String status,
                String country,
                String documentType,
                String provider,
                String providerReference,
                Long reviewedByUserId,
                Instant reviewedAt,
                String rejectionReason,
                Instant expiresAt,
                Instant createdAt,
                Instant updatedAt) {
            this(
                    userId,
                    kycLevel,
                    status,
                    country,
                    documentType,
                    provider,
                    providerReference,
                    reviewedByUserId,
                    reviewedAt,
                    rejectionReason,
                    expiresAt,
                    createdAt,
                    updatedAt,
                    "INDIVIDUAL",
                    "[]",
                    "NOT_REQUIRED");
        }
    }

    public record KycProviderInfo(
            String provider,
            boolean simulationEnabled,
            List<KycVerificationOption> verificationOptions) {}

    public record KycProviderResult(
            String providerReference,
            String externalUserId,
            String eventKey,
            String status,
            String rejectionReason,
            Instant occurredAt,
            String levelName,
            Instant evidenceExpiresAt) {}

    public record KycProviderSession(
            String provider,
            String providerReference,
            String launchToken,
            String redirectUrl,
            String status,
            boolean simulated) {}

    public record KycSimulationRequest(@NotBlank @Size(max = 20) String decision) {}

    public record KycSubmissionRequest(
            @NotBlank @Size(max = 20) String applicantType,
            @NotBlank @Size(max = 20) String kycLevel,
            @NotBlank @Size(min = 2, max = 2) String country,
            @NotBlank @Size(max = 40) String documentType,
            @Size(max = 40) String provider,
            @Size(max = 240) String providerReference,
            @Size(max = 8000) String submittedDocuments,
            @Size(max = 40) String faceVerificationStatus,
            @Size(max = 10) List<Long> documentIds,
            LocalDate documentExpiresOn,
            LocalDate addressIssuedOn,
            LocalDate documentIssuedOn) {
        public KycSubmissionRequest(
                String applicantType,
                String kycLevel,
                String country,
                String documentType,
                String provider,
                String providerReference,
                String submittedDocuments,
                String faceVerificationStatus,
                List<Long> documentIds) {
            this(
                    applicantType,
                    kycLevel,
                    country,
                    documentType,
                    provider,
                    providerReference,
                    submittedDocuments,
                    faceVerificationStatus,
                    documentIds,
                    null,
                    null,
                    null);
        }
    }

    public record KycSubmissionResponse(
            KycProfile profile, KycProviderSession verificationSession) {}

    public record KycUpdateRequest(
            String kycLevel,
            String status,
            String country,
            String documentType,
            String provider,
            String providerReference,
            String rejectionReason,
            Instant expiresAt) {}

    public record KycVerificationOption(String applicantType, String kycLevel) {}

    public record LoginLogQueryResponse(
            int count,
            List<LoginLogResponse> logs,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record LoginLogResponse(
            long loginId,
            Long userId,
            String result,
            String reason,
            String userAgent,
            String ipAddress,
            Instant createdAt) {}

    public record LoginRequest(
            @NotBlank @JsonAlias({"username", "email", "phone"}) String identifier,
            @NotBlank @Size(max = 128) String password) {}

    /** 用户站内通知的原生查询结果，携带深链接路由与上下文参数。 */
    public record NotificationView(
            long notificationId,
            String category,
            String title,
            String body,
            Instant readAt,
            Instant createdAt,
            String route,
            String routeParams) {}

    public record OperatingAccount(
            long userId,
            String username,
            String displayName,
            String status,
            String subAccountStatus,
            String subAccountPermissions,
            boolean parent) {}

    public record PasswordResetRequest(
            @NotBlank String identifier,
            @NotBlank @Size(min = 6, max = 6) String code,
            @NotBlank @Size(min = 8, max = 128) String newPassword) {}

    public record PasswordResetResponse(boolean accepted) {}

    public record PasswordResetStartRequest(@NotBlank String identifier) {}

    public record RegisterRequest(
            @Size(min = 3, max = 32) String username,
            @NotBlank @Size(min = 8, max = 128) String password,
            @Size(max = 254) String email,
            @Size(max = 32) String phone,
            @Size(max = 64) String inviteCode) {
        public RegisterRequest(String username, String password, String email, String phone) {
            this(username, password, email, phone, null);
        }

        public RegisterRequest(String username, String password, String email) {
            this(username, password, email, null, null);
        }
    }

    public record RiskTag(
            long tagId,
            long userId,
            String tagCode,
            String severity,
            String status,
            String source,
            String reason,
            Long createdByUserId,
            Long resolvedByUserId,
            Instant createdAt,
            Instant resolvedAt,
            Instant updatedAt) {}

    public record RiskTagCreateRequest(
            String tagCode, String severity, String source, String reason) {}

    public record SensitiveChallengeRequest(@NotBlank String sceneCode) {}

    public record SensitiveChallengeVerificationRequest(
            @NotBlank String sceneCode,
            @NotBlank @Size(min = 6, max = 6) String emailCode,
            @Size(min = 6, max = 6) String totpCode) {}

    public record SupportComplianceSummary(
            String kycLevel,
            String kycStatus,
            String country,
            Instant kycExpiresAt,
            int activeRiskTags,
            long criticalRiskTags,
            int openAmlCases,
            int maxAmlRiskScore) {}

    public record SupportOverview(
            Instant generatedAt, SupportUserSummary user, SupportComplianceSummary compliance) {}

    public record SupportTicket(
            long ticketId,
            long userId,
            String status,
            String priority,
            String category,
            String title,
            Long assignedAdminUserId,
            long createdByUserId,
            Long resolvedByUserId,
            Instant createdAt,
            Instant updatedAt,
            Instant closedAt) {}

    public record SupportTicketNote(
            long noteId,
            long ticketId,
            long adminUserId,
            String noteType,
            String visibility,
            String body,
            Instant createdAt) {}

    public record SupportUserSummary(
            long userId, String username, String email, String status, Instant createdAt) {}

    public record TicketMutation(SupportTicket ticket, List<SupportTicketNote> notes) {}

    public record UserMfaVerificationRequest(
            @NotBlank @Size(max = 128) String currentPassword,
            @NotBlank @Size(min = 6, max = 6) String totpCode) {}

    /** 已绑定的用户搜索；exactUserIdText保留原始数字文本（包括前导零）的搜索语义。 */
    public record UserQueryFilter(String term, String exactUserIdText, String status) {}

    public record UserSecuritySceneUpdateRequest(
            @NotNull Boolean enabled,
            @Size(min = 6, max = 6) String emailCode,
            @Size(min = 6, max = 6) String totpCode) {}
}
