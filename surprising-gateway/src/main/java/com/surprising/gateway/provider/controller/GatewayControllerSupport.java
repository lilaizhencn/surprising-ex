package com.surprising.gateway.provider.controller;

import com.surprising.gateway.provider.auth.controller.AdminApprovalRequestBinding;
import com.surprising.gateway.provider.auth.model.AuthModels.AdminRequestMetadata;
import com.surprising.gateway.provider.exception.GatewayExceptions.AdminApprovalRequiredException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Shared HTTP exception mapping and request-body helpers for Gateway controllers. */
public final class GatewayControllerSupport {
    private GatewayControllerSupport() {}

    public static <T> T run(Supplier<T> action) {
        return run(HttpStatus.BAD_REQUEST, HttpStatus.FORBIDDEN, action);
    }

    public static <T> T run(
            HttpStatus badArgStatus, HttpStatus illegalStateStatus, Supplier<T> action) {
        try {
            return action.get();
        } catch (AdminApprovalRequiredException ex) {
            throw new ResponseStatusException(
                    HttpStatus.PRECONDITION_REQUIRED, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(badArgStatus, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            if (illegalStateStatus == null) {
                throw ex;
            }
            throw new ResponseStatusException(illegalStateStatus, ex.getMessage(), ex);
        }
    }

    public static void runVoid(Runnable action) {
        runVoid(HttpStatus.BAD_REQUEST, HttpStatus.FORBIDDEN, action);
    }

    public static void runVoid(
            HttpStatus badArgStatus, HttpStatus illegalStateStatus, Runnable action) {
        run(
                badArgStatus,
                illegalStateStatus,
                () -> {
                    action.run();
                    return null;
                });
    }

    public static <T> T readBody(ObjectMapper objectMapper, byte[] body, Class<T> type) {
        try {
            return objectMapper.readValue(body == null ? new byte[0] : body, type);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("invalid request body", ex);
        }
    }

    public static AdminRequestMetadata adminMetadata(
            HttpServletRequest request, String approvalHeaderName) {
        return new AdminRequestMetadata(
                AdminApprovalRequestBinding.reference(request.getHeader(approvalHeaderName)),
                request.getMethod(),
                request.getRequestURI(),
                request.getQueryString());
    }
}
