package com.surprising.gateway.provider.auth.controller;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.trading.api.utils.Guards;
import java.util.Locale;

/** 创建审批的格式校验与规范化，状态、身份和有效期由 Service 裁决。 */
public final class AdminApprovalRequestBinding {
    private AdminApprovalRequestBinding() {}

    public static AdminApprovalCommand create(AdminApprovalCreateRequest r) {
        String service =
                requirePattern(
                        r.service(), true, "[a-z0-9][a-z0-9_-]{0,63}", "invalid approval service");
        String method =
                requirePattern(r.httpMethod(), false, "[A-Z]{3,16}", "invalid approval method");
        String path = r.requestPath() == null ? "" : r.requestPath().trim();
        Guards.rejectIf(
                !(path.startsWith("/api/v1/admin/gateway/") || path.startsWith("/api/v1/admin/"))
                        || path.length() > 2048,
                "invalid approval request path");
        String bodyHash = blankToNull(r.requestBodySha256());
        if (bodyHash != null) {
            bodyHash = bodyHash.toLowerCase(Locale.ROOT);
            if (!bodyHash.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("invalid request body hash");
        }
        String reason = r.reason() == null ? "" : r.reason().trim();
        Guards.rejectIf(reason.isBlank() || reason.length() > 1000, "approval reason is required");
        return new AdminApprovalCommand(
                service, method, path, blankToNull(r.queryString()), bodyHash, reason);
    }

    public static String decisionReason(String reason) {
        return blankToNull(reason);
    }

    public static AdminApprovalReference reference(String value) {
        if (Guards.isBlank(value)) return new AdminApprovalReference(null, false, false);
        try {
            return new AdminApprovalReference(
                    Long.parseLong(value.trim()), true, value.matches("[1-9][0-9]{0,18}"));
        } catch (NumberFormatException invalid) {
            return new AdminApprovalReference(null, true, false);
        }
    }

    private static String requirePattern(String raw, boolean lower, String regex, String error) {
        String s =
                raw == null
                        ? ""
                        : (lower
                                ? raw.trim().toLowerCase(Locale.ROOT)
                                : raw.trim().toUpperCase(Locale.ROOT));
        Guards.rejectIf(!s.matches(regex), error);
        return s;
    }

    private static String blankToNull(String value) {
        return Guards.isBlank(value) ? null : value.trim();
    }
}
