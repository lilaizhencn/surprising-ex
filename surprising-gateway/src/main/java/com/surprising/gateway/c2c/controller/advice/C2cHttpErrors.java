package com.surprising.gateway.c2c.controller.advice;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.provider.exception.GatewayExceptions.*;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import java.util.Map;
import java.util.Objects;
import org.springframework.dao.*;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/** C2C 模块 HTTP 错误状态分类与统一响应构造（由 {@code GlobalGatewayExceptionHandler} 统一挂载）。 */
public final class C2cHttpErrors {
    private record Spec(HttpStatus status, String code, String message) {}

    private C2cHttpErrors() {}

    public static ResponseEntity<Map<String, String>> handle(RuntimeException failure) {
        var spec = classify(failure);
        return error(spec.status(), spec.code(), spec.message());
    }

    /** HTTP响应和Controller失败审计使用相同分类；未知内部异常不暴露细节。 */
    public static HttpStatus status(RuntimeException failure) {
        return classify(failure).status();
    }

    public static ResponseEntity<Map<String, String>> error(
            HttpStatus status, String code, String message) {
        return ResponseEntity.status(status)
                .header("Cache-Control", "no-store")
                .body(
                        Map.of(
                                "code",
                                code,
                                "message",
                                Objects.requireNonNullElse(message, "操作未完成")));
    }

    private static Spec classify(RuntimeException failure) {
        return switch (failure) {
            case ProductUnavailableException ex ->
                    new Spec(HttpStatus.NOT_FOUND, "PRODUCT_NOT_ENABLED", ex.getMessage());
            case C2cProblem p ->
                    new Spec(
                            switch (p.reason()) {
                                case AUTHENTICATION_REQUIRED -> HttpStatus.UNAUTHORIZED;
                                case ACCESS_DENIED -> HttpStatus.FORBIDDEN;
                                case NOT_FOUND -> HttpStatus.NOT_FOUND;
                                case RATE_LIMITED -> HttpStatus.TOO_MANY_REQUESTS;
                                case CONFLICT -> HttpStatus.CONFLICT;
                                case UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
                            },
                            p.code(),
                            p.getMessage());
            case ArithmeticException ignored ->
                    new Spec(HttpStatus.BAD_REQUEST, "C2C_INVALID_REQUEST", "金额或数量超出精度、范围限制");
            case IllegalArgumentException ex ->
                    new Spec(
                            HttpStatus.BAD_REQUEST,
                            "C2C_INVALID_REQUEST",
                            ex.getMessage() == null ? "请求参数无效" : ex.getMessage());
            case HttpMessageNotReadableException ignored ->
                    new Spec(HttpStatus.BAD_REQUEST, "C2C_INVALID_REQUEST", "请求格式无效");
            case MethodArgumentTypeMismatchException ignored ->
                    new Spec(HttpStatus.BAD_REQUEST, "C2C_INVALID_REQUEST", "请求格式无效");
            case DataIntegrityViolationException ignored ->
                    new Spec(HttpStatus.CONFLICT, "C2C_CONFLICT", "资料已变更或与现有记录冲突，请刷新后重试");
            case ReadViewUnavailableException ignored ->
                    new Spec(
                            HttpStatus.SERVICE_UNAVAILABLE,
                            "C2C_UNAVAILABLE",
                            "资金查询视图暂不可用，请查询原请求，勿重复提交");
            case DataAccessException ignored ->
                    new Spec(
                            HttpStatus.SERVICE_UNAVAILABLE,
                            "C2C_STORAGE_UNAVAILABLE",
                            "C2C 数据暂不可用，请查询原请求，勿重复提交");
            case KycDocumentStorageException ignored ->
                    new Spec(
                            HttpStatus.SERVICE_UNAVAILABLE,
                            "C2C_ATTACHMENT_UNAVAILABLE",
                            "文件存储暂不可用，请使用原上传请求查询或重试");
            case MaxUploadSizeExceededException ignored ->
                    new Spec(HttpStatus.PAYLOAD_TOO_LARGE, "C2C_ATTACHMENT_TOO_LARGE", "文件超过上传限制");
            default ->
                    new Spec(
                            HttpStatus.INTERNAL_SERVER_ERROR,
                            "C2C_INTERNAL_ERROR",
                            "C2C 状态暂不可确认，请查询原请求，勿重复提交");
        };
    }
}
