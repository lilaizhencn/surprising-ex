package com.surprising.gateway.provider.exception;

import com.surprising.product.api.ProductLine;

public final class GatewayExceptions {
    private GatewayExceptions() {}

    public static class AdminApprovalRequiredException extends RuntimeException {
        public AdminApprovalRequiredException(String message) {
            super(message);
        }

        public AdminApprovalRequiredException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class AdminSystemForbiddenException extends RuntimeException {
        public AdminSystemForbiddenException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class AdminSystemUnauthorizedException extends RuntimeException {
        public AdminSystemUnauthorizedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class KycDocumentNotFoundException extends RuntimeException {
        public KycDocumentNotFoundException(String message) {
            super(message);
        }
    }

    public static class KycDocumentStorageException extends RuntimeException {
        public KycDocumentStorageException(String message) {
            super(message);
        }

        public KycDocumentStorageException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class KycDocumentStorageUnavailableException extends KycDocumentStorageException {
        public KycDocumentStorageUnavailableException(String message) {
            super(message);
        }
    }

    /** 划转估值/安全验证的原生失败；HTTP状态由网关协议入口映射。 */
    public static final class ProductTransferSecurityException extends RuntimeException {
        public enum Reason {
            VALUATION_UNAVAILABLE,
            VERIFICATION_REQUIRED
        }

        private final Reason reason;

        public ProductTransferSecurityException(Reason reason, String message) {
            this(reason, message, null);
        }

        public ProductTransferSecurityException(Reason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /** 原生产品就绪失败；禁止开始该产品的账户或交易操作，由协议入口决定响应。 */
    public static class ProductUnavailableException extends RuntimeException {
        private final ProductLine product;

        public ProductUnavailableException(ProductLine product) {
            super("product is not enabled: " + product);
            this.product = product;
        }

        public ProductLine product() {
            return product;
        }
    }

    /** 安全操作尚未通过所需验证；入口将其映射为验证前置条件不足。 */
    public static class SecurityVerificationRequiredException extends RuntimeException {
        public SecurityVerificationRequiredException() {
            super("security verification is required or invalid");
        }
    }

    public static class SupportForbiddenException extends RuntimeException {
        public SupportForbiddenException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class SupportTicketNotFoundException extends RuntimeException {
        public SupportTicketNotFoundException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class SupportUnauthorizedException extends RuntimeException {
        public SupportUnauthorizedException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
