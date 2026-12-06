package com.surprising.websocket.provider.controller;

import com.surprising.websocket.provider.model.WsProviderModels.WebSocketAdminMetrics;
import com.surprising.websocket.provider.service.SubscriptionRegistry;
import org.springframework.web.bind.annotation.*;

/** Exposes shared WebSocket metrics directly as a root MVC controller behind gateway security. */
@RestController
@RequestMapping("/api/v1/admin/websocket")
public class WebSocketAdminController {
    private final SubscriptionRegistry registry;

    public WebSocketAdminController(SubscriptionRegistry registry) {
        this.registry = registry;
    }

    @GetMapping("/metrics")
    public WebSocketAdminMetrics metrics(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @RequestHeader(value = "X-Admin-Username", required = false) String adminUsername) {
        return registry.metrics(adminUserId, adminUsername);
    }
}
