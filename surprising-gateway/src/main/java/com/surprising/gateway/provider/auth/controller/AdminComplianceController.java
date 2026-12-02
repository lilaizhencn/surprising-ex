package com.surprising.gateway.provider.auth.controller;

import static com.surprising.gateway.provider.controller.GatewayControllerSupport.adminMetadata;
import static com.surprising.gateway.provider.controller.GatewayControllerSupport.readBody;
import static com.surprising.gateway.provider.controller.GatewayControllerSupport.run;
import static com.surprising.gateway.provider.controller.GatewayControllerSupport.runVoid;

import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.service.AdminApprovalService;
import com.surprising.gateway.provider.auth.service.AuthService;
import com.surprising.gateway.provider.auth.service.ComplianceService;
import com.surprising.gateway.provider.auth.utils.ComplianceValidation;
import com.surprising.gateway.provider.compliance.por.model.PorModels.PorSnapshotSummary;
import com.surprising.gateway.provider.compliance.por.service.ProofOfReservesService;
import com.surprising.gateway.provider.exception.KycDocumentNotFoundException;
import com.surprising.gateway.provider.exception.KycDocumentStorageException;
import com.surprising.trading.api.utils.AdminCursorPage;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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

    public AdminComplianceController(ComplianceService complianceService, ObjectMapper objectMapper) {
        this(complianceService, objectMapper, null, null, null);
    }

    @Autowired
    public AdminComplianceController(ComplianceService complianceService,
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
    public ComplianceUserQueryResponse users(@RequestHeader("Authorization") String authorization,
                                             @RequestParam(value = "userId", required = false) Long userId,
                                             @RequestParam(value = "kycStatus", required = false) String kycStatus,
                                             @RequestParam(value = "tagCode", required = false) String tagCode,
                                             @RequestParam(value = "limit", defaultValue = "100") int limit,
                                             @RequestParam(value = "cursor", required = false) String cursor,
                                             @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            AdminCursorPage.CursorPage<ComplianceUserSummary> page = complianceService.adminUsersPage(
                    authorization, userId, ComplianceValidation.nullableUpper(kycStatus),
                    ComplianceValidation.nullableTag(tagCode), AuthPageRequestBinding.complianceUsers(limit, cursor, sort));
            return new ComplianceUserQueryResponse(page.items().size(), page.items(), page.nextCursor(),
                    page.hasMore(), page.sort(), page.limit());
        });
    }

    @GetMapping("/users/{userId}")
    public ComplianceUserDetailResponse user(@RequestHeader("Authorization") String authorization,
                                             @PathVariable("userId") long userId) {
        return run(() -> {
            ComplianceService.AdminComplianceUserDetail detail = complianceService.adminUser(authorization, userId);
            return new ComplianceUserDetailResponse(
                    detail.user(), detail.kyc(), detail.kycDocuments(), detail.riskTags(), detail.amlCases());
        });
    }

    @GetMapping("/risk-tags")
    public RiskTagQueryResponse riskTags(@RequestHeader("Authorization") String authorization,
                                         @RequestParam(value = "userId", required = false) Long userId,
                                         @RequestParam(value = "status", required = false) String status,
                                         @RequestParam(value = "limit", defaultValue = "100") int limit,
                                         @RequestParam(value = "cursor", required = false) String cursor,
                                         @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            AdminCursorPage.CursorPage<RiskTag> page = complianceService.adminRiskTagsPage(
                    authorization, userId, ComplianceValidation.nullableUpper(status),
                    AuthPageRequestBinding.riskTags(limit, cursor, sort));
            return new RiskTagQueryResponse(page.items().size(), page.items(), page.nextCursor(),
                    page.hasMore(), page.sort(), page.limit());
        });
    }

    @GetMapping("/aml-cases")
    public AmlCaseQueryResponse amlCases(@RequestHeader("Authorization") String authorization,
                                         @RequestParam(value = "userId", required = false) Long userId,
                                         @RequestParam(value = "status", required = false) String status,
                                         @RequestParam(value = "limit", defaultValue = "100") int limit,
                                         @RequestParam(value = "cursor", required = false) String cursor,
                                         @RequestParam(value = "sort", required = false) String sort) {
        return run(() -> {
            AdminCursorPage.CursorPage<AmlCase> page = complianceService.adminAmlCasesPage(
                    authorization, userId, ComplianceValidation.nullableUpper(status),
                    AuthPageRequestBinding.amlCases(limit, cursor, sort));
            return new AmlCaseQueryResponse(page.items().size(), page.items(), page.nextCursor(),
                    page.hasMore(), page.sort(), page.limit());
        });
    }

    @PostMapping("/users/{userId}/kyc")
    public KycProfile updateKyc(@RequestHeader("Authorization") String authorization,
                                @PathVariable("userId") long userId,
                                @RequestBody byte[] body,
                                HttpServletRequest httpRequest) {
        return run(() -> {
            KycUpdateRequest request = ComplianceRequestBinding.review(readBody(objectMapper, body, KycUpdateRequest.class));
            return complianceService.adminUpsertKyc(authorization, userId, request,
                    adminMetadata(httpRequest, complianceService.approvalHeaderName()), body);
        });
    }

    @GetMapping("/users/{userId}/kyc/documents")
    public List<KycDocument> kycDocuments(@RequestHeader("Authorization") String authorization,
                                          @PathVariable long userId) {
        return run(() -> complianceService.adminKycDocuments(authorization, userId));
    }

    @GetMapping("/users/{userId}/kyc/documents/{documentId}")
    public ResponseEntity<byte[]> kycDocument(@RequestHeader("Authorization") String authorization,
                                              @PathVariable long userId,
                                              @PathVariable long documentId) {
        return run(() -> {
            try {
                ComplianceService.KycDocumentContent content = complianceService.adminKycDocument(authorization, userId, documentId);
                MediaType mediaType = MediaType.parseMediaType(content.document().contentType());
                String extension = MediaType.APPLICATION_PDF.includes(mediaType)
                        ? ".pdf" : MediaType.IMAGE_PNG.includes(mediaType) ? ".png" : ".jpg";
                return ResponseEntity.ok()
                        .contentType(mediaType)
                        .contentLength(content.content().length)
                        .header(HttpHeaders.CONTENT_DISPOSITION,
                                "inline; filename=\"kyc-document-" + documentId + extension + "\"")
                        .body(content.content());
            } catch (KycDocumentNotFoundException ex) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
            } catch (KycDocumentStorageException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
            }
        });
    }

    @PostMapping("/users/{userId}/risk-tags")
    public RiskTag createRiskTag(@RequestHeader("Authorization") String authorization,
                                 @PathVariable("userId") long userId,
                                 @RequestBody byte[] body,
                                 HttpServletRequest httpRequest) {
        return run(() -> {
            RiskTagCreateRequest request = ComplianceRequestBinding.riskTag(readBody(objectMapper, body, RiskTagCreateRequest.class));
            return complianceService.adminCreateRiskTag(authorization, userId, request,
                    adminMetadata(httpRequest, complianceService.approvalHeaderName()), body);
        });
    }

    @PostMapping("/risk-tags/{tagId}/resolve")
    public RiskTag resolveRiskTag(@RequestHeader("Authorization") String authorization,
                                  @PathVariable("tagId") long tagId,
                                  @RequestBody(required = false) byte[] body,
                                  HttpServletRequest httpRequest) {
        return run(() -> complianceService.adminResolveRiskTag(
                authorization, tagId, adminMetadata(httpRequest, complianceService.approvalHeaderName()), body));
    }

    @PostMapping("/users/{userId}/aml-cases")
    public AmlCase createAmlCase(@RequestHeader("Authorization") String authorization,
                                 @PathVariable("userId") long userId,
                                 @RequestBody byte[] body,
                                 HttpServletRequest httpRequest) {
        return run(() -> {
            AmlCaseCreateRequest request = ComplianceRequestBinding.amlCase(readBody(objectMapper, body, AmlCaseCreateRequest.class));
            return complianceService.adminCreateAmlCase(authorization, userId, request,
                    adminMetadata(httpRequest, complianceService.approvalHeaderName()), body);
        });
    }

    @PostMapping("/aml-cases/{caseId}/status")
    public AmlCase updateAmlCaseStatus(@RequestHeader("Authorization") String authorization,
                                       @PathVariable("caseId") long caseId,
                                       @RequestBody byte[] body,
                                       HttpServletRequest httpRequest) {
        return run(() -> {
            AmlCaseStatusUpdateRequest request = ComplianceRequestBinding.amlStatus(
                    readBody(objectMapper, body, AmlCaseStatusUpdateRequest.class));
            return complianceService.adminUpdateAmlCaseStatus(authorization, caseId, request,
                    adminMetadata(httpRequest, complianceService.approvalHeaderName()), body);
        });
    }

    @GetMapping("/por/latest")
    public Map<String, Object> latestPor(@RequestHeader("Authorization") String authorization) {
        requirePorRead(authorization);
        PorSnapshotSummary latest = porService.getLatestSummary();
        if (latest == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no PoR snapshot recorded");
        }
        return mapPorSummary(latest);
    }

    @GetMapping("/por/history")
    public List<Map<String, Object>> porHistory(@RequestHeader("Authorization") String authorization) {
        requirePorRead(authorization);
        return porService.listSnapshots().stream().map(AdminComplianceController::mapPorSummary).toList();
    }

    @PostMapping("/por/snapshot/trigger")
    public Map<String, Object> triggerPorSnapshot(@RequestHeader("Authorization") String authorization,
                                                    @RequestBody(required = false) byte[] body,
                                                    HttpServletRequest httpRequest) {
        if (porService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PoR service unavailable");
        }
        return run(() -> {
            if (approvalService != null) {
                approvalService.requireWrite(
                        authorization, "admin.compliance.write", "gateway-admin",
                        adminMetadata(httpRequest, complianceService.approvalHeaderName()), body == null ? new byte[0] : body);
            } else if (authService != null) {
                authService.requireAdminPermission(authorization, "admin.compliance.write");
            }
            PorSnapshotSummary created = porService.triggerSnapshotFromDatabase();
            Map<String, Object> res = new LinkedHashMap<>(mapPorSummary(created));
            res.put("ok", true);
            return res;
        });
    }

    private void requirePorRead(String authorization) {
        if (porService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PoR service unavailable");
        }
        if (authService != null) {
            runVoid(() -> authService.requireAdminPermission(authorization, "admin.compliance.read"));
        }
    }

    private static Map<String, Object> mapPorSummary(PorSnapshotSummary s) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("snapshotId", s.snapshotId());
        row.put("timestamp", s.snapshotTime() == null ? System.currentTimeMillis() : s.snapshotTime().toEpochMilli());
        row.put("merkleRoot", s.rootHash());
        row.put("totalReserveUsd", String.format(Locale.ROOT, "%,d.00", s.totalReserveUsd()));
        row.put("totalLiabilityUsd", String.format(Locale.ROOT, "%,d.00", s.totalLiabilityUsd()));
        row.put("reserveRatioPct", String.format(Locale.ROOT, "%.2f%%", s.reserveRatioPpm() / 10_000.0));
        row.put("includedAccountCount", s.totalUserCount());
        row.put("status", s.reserveRatioPpm() >= 1_000_000L ? "VERIFIED_100_PERCENT" : "UNDER_RESERVED");
        return row;
    }

    public record ComplianceUserQueryResponse(int count, List<ComplianceUserSummary> users,
                                              String nextCursor, boolean hasMore, String sort, int limit) {
        public ComplianceUserQueryResponse(int count, List<ComplianceUserSummary> users) {
            this(count, users, null, false, null, count);
        }
    }

    public record ComplianceUserDetailResponse(AuthenticatedUser user, KycProfile kyc,
                                               List<KycDocument> kycDocuments, List<RiskTag> riskTags, List<AmlCase> amlCases) {
    }

    public record RiskTagQueryResponse(int count, List<RiskTag> tags,
                                       String nextCursor, boolean hasMore, String sort, int limit) {
        public RiskTagQueryResponse(int count, List<RiskTag> tags) {
            this(count, tags, null, false, "createdAt.desc", count);
        }
    }

    public record AmlCaseQueryResponse(int count, List<AmlCase> cases,
                                       String nextCursor, boolean hasMore, String sort, int limit) {
        public AmlCaseQueryResponse(int count, List<AmlCase> cases) {
            this(count, cases, null, false, "updatedAt.desc", count);
        }
    }
}
