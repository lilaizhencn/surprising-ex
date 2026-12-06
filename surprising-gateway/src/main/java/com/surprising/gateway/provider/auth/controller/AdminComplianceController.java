package com.surprising.gateway.provider.auth.controller;

import static com.surprising.gateway.provider.controller.GatewayControllerSupport.*;

import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.service.*;
import com.surprising.gateway.provider.auth.utils.ComplianceValidation;
import com.surprising.gateway.provider.compliance.por.model.PorModels.PorSnapshotSummary;
import com.surprising.gateway.provider.compliance.por.service.ProofOfReservesService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/admin/compliance")
public class AdminComplianceController {
    private final ComplianceService complianceService;
    private final ObjectMapper objectMapper;
    private final ProofOfReservesService porService;
    private final AuthService authService;
    private final AdminApprovalService approvalService;

    public AdminComplianceController(
            ComplianceService complianceService, ObjectMapper objectMapper) {
        this(complianceService, objectMapper, null, null, null);
    }

    @Autowired
    public AdminComplianceController(
            ComplianceService complianceService,
            ObjectMapper objectMapper,
            @Autowired(required = false) ProofOfReservesService porService,
            @Autowired(required = false) AuthService authService,
            @Autowired(required = false) AdminApprovalService approvalService) {
        this.complianceService = complianceService;
        this.objectMapper = objectMapper;
        this.porService = porService;
        this.authService = authService;
        this.approvalService = approvalService;
    }

    @GetMapping("/users")
    public ComplianceUserQueryResponse users(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "userId", required = false) Long userId,
            @RequestParam(value = "kycStatus", required = false) String kycStatus,
            @RequestParam(value = "tagCode", required = false) String tagCode,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            var p =
                    complianceService.adminUsersPage(
                            auth,
                            userId,
                            ComplianceValidation.nullableUpper(kycStatus),
                            ComplianceValidation.nullableTag(tagCode),
                            AuthPageRequestBinding.complianceUsers(limit, cursor, sort));
            return new ComplianceUserQueryResponse(
                    p.items().size(), p.items(), p.nextCursor(), p.hasMore(), p.sort(), p.limit());
        });
    }

    @GetMapping("/users/{userId}")
    public ComplianceUserDetailResponse user(
            @RequestHeader("Authorization") String auth, @PathVariable("userId") long userId) {
        return run(() -> {
            var d = complianceService.adminUser(auth, userId);
            return new ComplianceUserDetailResponse(
                    d.user(), d.kyc(), d.kycDocuments(), d.riskTags(), d.amlCases());
        });
    }

    @GetMapping("/risk-tags")
    public RiskTagQueryResponse riskTags(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "userId", required = false) Long userId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            var p =
                    complianceService.adminRiskTagsPage(
                            auth,
                            userId,
                            ComplianceValidation.nullableUpper(status),
                            AuthPageRequestBinding.riskTags(limit, cursor, sort));
            return new RiskTagQueryResponse(
                    p.items().size(), p.items(), p.nextCursor(), p.hasMore(), p.sort(), p.limit());
        });
    }

    @GetMapping("/aml-cases")
    public AmlCaseQueryResponse amlCases(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "userId", required = false) Long userId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            var p =
                    complianceService.adminAmlCasesPage(
                            auth,
                            userId,
                            ComplianceValidation.nullableUpper(status),
                            AuthPageRequestBinding.amlCases(limit, cursor, sort));
            return new AmlCaseQueryResponse(
                    p.items().size(), p.items(), p.nextCursor(), p.hasMore(), p.sort(), p.limit());
        });
    }

    @PostMapping("/users/{userId}/kyc")
    public KycProfile updateKyc(
            @RequestHeader("Authorization") String auth,
            @PathVariable("userId") long userId,
            @RequestBody byte[] body,
            HttpServletRequest req) {
        return run(() ->
                complianceService.adminUpsertKyc(
                        auth,
                        userId,
                        ComplianceRequestBinding.review(
                                readBody(objectMapper, body, KycUpdateRequest.class)),
                        meta(req),
                        body));
    }

    @GetMapping("/users/{userId}/kyc/documents")
    public List<KycDocument> kycDocuments(
            @RequestHeader("Authorization") String auth, @PathVariable long userId) {
        return run(() -> complianceService.adminKycDocuments(auth, userId));
    }

    @GetMapping("/users/{userId}/kyc/documents/{documentId}")
    public ResponseEntity<byte[]> kycDocument(
            @RequestHeader("Authorization") String auth,
            @PathVariable long userId,
            @PathVariable long documentId) {
        return run(() ->
                ComplianceRequestBinding.documentResponse(
                        () -> complianceService.adminKycDocument(auth, userId, documentId)));
    }

    @PostMapping("/users/{userId}/risk-tags")
    public RiskTag createRiskTag(
            @RequestHeader("Authorization") String auth,
            @PathVariable("userId") long userId,
            @RequestBody byte[] body,
            HttpServletRequest req) {
        return run(() ->
                complianceService.adminCreateRiskTag(
                        auth,
                        userId,
                        ComplianceRequestBinding.riskTag(
                                readBody(objectMapper, body, RiskTagCreateRequest.class)),
                        meta(req),
                        body));
    }

    @PostMapping("/risk-tags/{tagId}/resolve")
    public RiskTag resolveRiskTag(
            @RequestHeader("Authorization") String auth,
            @PathVariable("tagId") long tagId,
            @RequestBody(required = false) byte[] body,
            HttpServletRequest req) {
        return run(() -> complianceService.adminResolveRiskTag(auth, tagId, meta(req), body));
    }

    @PostMapping("/users/{userId}/aml-cases")
    public AmlCase createAmlCase(
            @RequestHeader("Authorization") String auth,
            @PathVariable("userId") long userId,
            @RequestBody byte[] body,
            HttpServletRequest req) {
        return run(() ->
                complianceService.adminCreateAmlCase(
                        auth,
                        userId,
                        ComplianceRequestBinding.amlCase(
                                readBody(objectMapper, body, AmlCaseCreateRequest.class)),
                        meta(req),
                        body));
    }

    @PostMapping("/aml-cases/{caseId}/status")
    public AmlCase updateAmlCaseStatus(
            @RequestHeader("Authorization") String auth,
            @PathVariable("caseId") long caseId,
            @RequestBody byte[] body,
            HttpServletRequest req) {
        return run(() ->
                complianceService.adminUpdateAmlCaseStatus(
                        auth,
                        caseId,
                        ComplianceRequestBinding.amlStatus(
                                readBody(objectMapper, body, AmlCaseStatusUpdateRequest.class)),
                        meta(req),
                        body));
    }

    @GetMapping("/por/latest")
    public Map<String, Object> latestPor(@RequestHeader("Authorization") String auth) {
        requirePorRead(auth);
        PorSnapshotSummary latest = porService.getLatestSummary();
        if (latest == null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no PoR snapshot recorded");
        return mapPorSummary(latest);
    }

    @GetMapping("/por/history")
    public List<Map<String, Object>> porHistory(@RequestHeader("Authorization") String auth) {
        requirePorRead(auth);
        return porService.listSnapshots().stream()
                .map(AdminComplianceController::mapPorSummary)
                .toList();
    }

    @PostMapping("/por/snapshot/trigger")
    public Map<String, Object> triggerPorSnapshot(
            @RequestHeader("Authorization") String auth,
            @RequestBody(required = false) byte[] body,
            HttpServletRequest req) {
        if (porService == null)
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "PoR service unavailable");
        return run(() -> {
            if (approvalService != null)
                approvalService.requireWrite(
                        auth,
                        "admin.compliance.write",
                        "gateway-admin",
                        meta(req),
                        body == null ? new byte[0] : body);
            else if (authService != null)
                authService.requireAdminPermission(auth, "admin.compliance.write");
            Map<String, Object> res =
                    new LinkedHashMap<>(mapPorSummary(porService.triggerSnapshotFromDatabase()));
            res.put("ok", true);
            return res;
        });
    }

    private AdminRequestMetadata meta(HttpServletRequest req) {
        return adminMetadata(req, complianceService.approvalHeaderName());
    }

    private void requirePorRead(String auth) {
        if (porService == null)
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "PoR service unavailable");
        if (authService != null)
            runVoid(() -> authService.requireAdminPermission(auth, "admin.compliance.read"));
    }

    private static Map<String, Object> mapPorSummary(PorSnapshotSummary s) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("snapshotId", s.snapshotId());
        row.put(
                "timestamp",
                s.snapshotTime() == null
                        ? System.currentTimeMillis()
                        : s.snapshotTime().toEpochMilli());
        row.put("merkleRoot", s.rootHash());
        row.put("totalReserveUsd", String.format(Locale.ROOT, "%,d.00", s.totalReserveUsd()));
        row.put("totalLiabilityUsd", String.format(Locale.ROOT, "%,d.00", s.totalLiabilityUsd()));
        row.put(
                "reserveRatioPct",
                String.format(Locale.ROOT, "%.2f%%", s.reserveRatioPpm() / 10_000.0));
        row.put("includedAccountCount", s.totalUserCount());
        row.put(
                "status",
                s.reserveRatioPpm() >= 1_000_000L ? "VERIFIED_100_PERCENT" : "UNDER_RESERVED");
        return row;
    }

    public record ComplianceUserQueryResponse(
            int count,
            List<ComplianceUserSummary> users,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {
        public ComplianceUserQueryResponse(int count, List<ComplianceUserSummary> users) {
            this(count, users, null, false, null, count);
        }
    }

    public record ComplianceUserDetailResponse(
            AuthenticatedUser user,
            KycProfile kyc,
            List<KycDocument> kycDocuments,
            List<RiskTag> riskTags,
            List<AmlCase> amlCases) {}

    public record RiskTagQueryResponse(
            int count,
            List<RiskTag> tags,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {
        public RiskTagQueryResponse(int count, List<RiskTag> tags) {
            this(count, tags, null, false, "createdAt.desc", count);
        }
    }

    public record AmlCaseQueryResponse(
            int count,
            List<AmlCase> cases,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {
        public AmlCaseQueryResponse(int count, List<AmlCase> cases) {
            this(count, cases, null, false, "updatedAt.desc", count);
        }
    }
}
