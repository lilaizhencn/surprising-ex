package com.surprising.gateway.provider.notification.controller;

import com.surprising.trading.api.utils.Guards;
import com.surprising.gateway.provider.auth.model.CurrentUser;
import com.surprising.gateway.provider.notification.model.NotificationModels.UserDeviceToken;
import com.surprising.gateway.provider.notification.service.DeviceRegistrationService;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/user/devices")
public class DeviceTokenController {

    private final DeviceRegistrationService deviceService;

    public DeviceTokenController(DeviceRegistrationService deviceService) {
        this.deviceService = deviceService;
    }

    public record RegisterDeviceRequest(
            String deviceToken,
            String platform,
            String deviceName,
            String locale
    ) {}

    public record UnregisterDeviceRequest(
            String deviceToken
    ) {}

    @PostMapping("/register")
    public Map<String, Object> register(
            @CurrentUser long userId,
            @RequestBody RegisterDeviceRequest request) {
        if (Guards.isBlank(request.deviceToken())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "deviceToken is required");
        }
        deviceService.registerDevice(userId, request.deviceToken(), request.platform(), request.deviceName(), request.locale());
        return Map.of("success", true, "message", "device registered");
    }

    @PostMapping("/unregister")
    public Map<String, Object> unregister(
            @CurrentUser long userId,
            @RequestBody UnregisterDeviceRequest request) {
        if (Guards.isBlank(request.deviceToken())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "deviceToken is required");
        }
        boolean unregistered = deviceService.unregisterDevice(userId, request.deviceToken());
        return Map.of("success", unregistered);
    }

    @GetMapping
    public List<UserDeviceToken> listMyDevices(@CurrentUser long userId) {
        return deviceService.getUserDevices(userId);
    }
}
