package com.surprising.account.provider.exception;

import com.surprising.trading.api.utils.Guards;
public final class AccountCommandRejectedException extends IllegalStateException {

    private final String errorCode;
    private final String resultPayload;

    public AccountCommandRejectedException(String errorCode, String message) {
        this(errorCode, message, null);
    }

    public AccountCommandRejectedException(String errorCode, String message, String resultPayload) {
        super(message);
        Guards.requireNonBlank(errorCode, "errorCode is required");
        this.errorCode = errorCode;
        this.resultPayload = resultPayload;
    }

    public String errorCode() {
        return errorCode;
    }

    public String resultPayload() {
        return resultPayload;
    }
}
