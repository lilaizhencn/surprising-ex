package com.surprising.derivatives.lifecycle.support;

import com.surprising.trading.api.utils.Guards;

public interface LifecycleConfigUpdate {
    Long expectedVersion();

    String reason();

    static void validate(String admin, LifecycleConfigUpdate request) {
        if (request == null
                || request.expectedVersion() == null
                || request.expectedVersion() < 1
                || admin == null
                || !admin.matches("[1-9][0-9]*")
                || Guards.isBlank(request.reason())
                || request.reason().length() > 1000)
            throw new IllegalArgumentException(
                    "expectedVersion, administrator and reason (1-1000 characters) are required");
    }
}
