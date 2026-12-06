package com.surprising.gateway.c2c.controller;

import com.surprising.gateway.c2c.model.C2cModels.C2cAdminRequest;
import com.surprising.gateway.provider.auth.controller.AdminApprovalRequestBinding;
import com.surprising.gateway.provider.auth.service.AdminApprovalService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

@Component
public final class C2cAdminRequestBinding {
    private final AdminApprovalService approvals;

    public C2cAdminRequestBinding(AdminApprovalService approvals) {
        this.approvals = approvals;
    }

    public C2cAdminRequest bind(HttpServletRequest req) {
        return new C2cAdminRequest(
                AdminApprovalRequestBinding.reference(
                        req.getHeader(approvals.approvalHeaderName())),
                req.getMethod(),
                req.getRequestURI(),
                req.getQueryString(),
                req.getHeader("User-Agent"),
                req.getRemoteAddr());
    }
}
