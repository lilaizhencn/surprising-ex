package com.surprising.gateway.provider.controller;

import com.surprising.gateway.provider.service.CustodyWalletWebhookService;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class CustodyWalletWebhookController {
    private final CustodyWalletWebhookService service;

    public CustodyWalletWebhookController(CustodyWalletWebhookService service) {
        this.service = service;
    }

    @PostMapping("/api/v1/internal/wallet/webhooks/custody")
    public ResponseEntity<?> receive(
            @RequestHeader("X-Custody-Event-Id") String eventId,
            @RequestHeader("X-Custody-Event-Type") String eventType,
            @RequestHeader("X-Custody-Timestamp") String timestamp,
            @RequestHeader("X-Custody-Signature") String signature,
            @RequestBody byte[] body) {
        try {
            if ("WEBHOOK.VERIFICATION".equals(eventType))
                return ResponseEntity.ok(
                        service.verificationChallenge(
                                eventId, eventType, timestamp, signature, body));
            service.handle(eventId, eventType, timestamp, signature, body);
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), ex);
        }
    }
}
