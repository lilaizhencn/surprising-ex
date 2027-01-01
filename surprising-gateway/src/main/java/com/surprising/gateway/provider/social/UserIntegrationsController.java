package com.surprising.gateway.provider.social;

import com.surprising.gateway.provider.auth.model.CurrentUser;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/user/integrations")
@RequiredArgsConstructor
public class UserIntegrationsController {
    private final UserIntegrationsService service;

    public record ApprovalRequest(String actionType, String summary) {}

    @GetMapping("/summary")
    public Map<String, Object> summary(@CurrentUser long userId) {
        return service.summary(userId);
    }

    @GetMapping("/security-score")
    public Map<String, Object> securityScore(@CurrentUser long userId) {
        return service.computeSecurityScore(userId);
    }

    @PostMapping("/telegram/approvals")
    public Map<String, Object> requestApproval(
            @CurrentUser long userId,
            @RequestBody(required = false) ApprovalRequest request) {
        return service.requestTelegramApproval(
                userId,
                request == null ? null : request.actionType(),
                request == null ? null : request.summary());
    }

    @GetMapping("/telegram/approvals/{approvalId}")
    public UserIntegrationsRepository.TelegramApprovalRecord getApproval(
            @CurrentUser long userId, @PathVariable("approvalId") String approvalId) {
        return service.getApproval(userId, approvalId)
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "审批记录不存在"));
    }

    @PostMapping("/tasks/{taskCode}/claim")
    public Map<String, Object> claimTask(
            @CurrentUser long userId, @PathVariable("taskCode") String taskCode) {
        return service.claimTask(userId, taskCode);
    }

    @GetMapping(value = "/google/statement.csv", produces = "text/csv;charset=UTF-8")
    public ResponseEntity<byte[]> exportStatementCsv(
            @CurrentUser long userId,
            @RequestParam(value = "days", defaultValue = "30") int days) {
        String csv = service.buildStatementCsv(userId, days);
        return ResponseEntity.ok()
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"aetern-statement-" + days + "d.csv\"")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping(value = "/google/calendar.ics", produces = "text/calendar;charset=UTF-8")
    public ResponseEntity<byte[]> exportCalendarIcs(@CurrentUser long userId) {
        String ics = service.buildExpiryCalendarIcs();
        return ResponseEntity.ok()
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"aetern-expiries.ics\"")
                .contentType(MediaType.parseMediaType("text/calendar;charset=UTF-8"))
                .body(ics.getBytes(StandardCharsets.UTF_8));
    }
}
