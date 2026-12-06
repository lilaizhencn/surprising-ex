package com.surprising.realtime.api;

import com.surprising.aeron.protocol.CoreProtocolModels.RealtimeFrame;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;

public record RealtimeRoute(
        ProductLine productLine, long userId, String channel, String instrumentId) {
    public RealtimeRoute {
        Guards.rejectIf(
                productLine == null || userId < 0 || channel == null || instrumentId == null,
                "invalid route");
        if (userId > 0) {
            channel = "USER";
            instrumentId = "";
        }
    }

    public String key() {
        return productLine.name()
                + ":"
                + (userId > 0 ? "user:" + userId : "public:" + channel + ":" + instrumentId);
    }

    public static RealtimeRoute of(RealtimeFrame f) {
        return new RealtimeRoute(f.productLine(), f.userId(), f.kind().name(), f.instrumentId());
    }
}
