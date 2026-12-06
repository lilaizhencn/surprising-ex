package com.surprising.gateway.provider.auth.service;

import com.surprising.gateway.provider.auth.client.KycProviderRegistry;
import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.repository.*;
import com.surprising.gateway.provider.auth.utils.ComplianceValidation;
import com.surprising.gateway.provider.service.*;
import com.surprising.trading.api.utils.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在服务层聚合合规用户投影以及 KYC、风险标签、AML case 单表仓储。 */
@Service
public class ComplianceService {
    private static final Set<String> DOC_TYPES =
            Set.of("ID_CARD", "PASSPORT", "DRIVING_LICENSE", "RESIDENCE_PERMIT");
    private static final Set<String> PROVIDER_STATUSES =
            Set.of("PENDING", "VERIFIED", "REJECTED", "EXPIRED");
    private static final Set<String> OPEN_AML_STATUSES =
            Set.of("OPEN", "REVIEWING", "ESCALATED", "RESTRICTED");
    private final ComplianceUserProjectionRepository userProjectionRepository;
    private final ComplianceKycRepository kycRepository;
    private final KycProviderEventRepository providerEvents;
    private final AuthService authService;
    private final AdminAuthService adminAuthService;
    private final AdminApprovalService approvalService;
    private final KycDocumentService kycDocumentService;
    private final AdminAuditRepository adminAuditRepository;
    private final AuthPersistenceService authPersistence;
    private final SecurityNotificationService notifications;
    private final KycProviderRegistry kycProviders;
    private final CountryRepository countries;
    private final ComplianceAmlRiskService amlRiskService;

    public ComplianceService(
            ComplianceUserProjectionRepository userProjectionRepository,
            ComplianceKycRepository kycRepository,
            KycProviderEventRepository providerEvents,
            ComplianceRiskTagRepository riskTagRepository,
            ComplianceAmlCaseRepository amlCaseRepository,
            AuthService authService,
            AdminApprovalService approvalService,
            KycDocumentService kycDocumentService,
            AdminAuditRepository adminAuditRepository,
            AuthPersistenceService authPersistence,
            SecurityNotificationService notifications,
            KycProviderRegistry kycProviders,
            CountryRepository countries) {
        this(
                userProjectionRepository,
                kycRepository,
                providerEvents,
                riskTagRepository,
                amlCaseRepository,
                authService,
                new AdminAuthService(authService.properties(), authPersistence, authService),
                approvalService,
                kycDocumentService,
                adminAuditRepository,
                authPersistence,
                notifications,
                kycProviders,
                countries);
    }

    @Autowired
    public ComplianceService(
            ComplianceUserProjectionRepository userProjectionRepository,
            ComplianceKycRepository kycRepository,
            KycProviderEventRepository providerEvents,
            ComplianceRiskTagRepository riskTagRepository,
            ComplianceAmlCaseRepository amlCaseRepository,
            AuthService authService,
            AdminAuthService adminAuthService,
            AdminApprovalService approvalService,
            KycDocumentService kycDocumentService,
            AdminAuditRepository adminAuditRepository,
            AuthPersistenceService authPersistence,
            SecurityNotificationService notifications,
            KycProviderRegistry kycProviders,
            CountryRepository countries) {
        this.userProjectionRepository = userProjectionRepository;
        this.kycRepository = kycRepository;
        this.providerEvents = providerEvents;
        this.authService = authService;
        this.adminAuthService = adminAuthService;
        this.approvalService = approvalService;
        this.kycDocumentService = kycDocumentService;
        this.adminAuditRepository = adminAuditRepository;
        this.authPersistence = authPersistence;
        this.notifications = notifications;
        this.kycProviders = kycProviders;
        this.countries = countries;
        this.amlRiskService =
                new ComplianceAmlRiskService(
                        riskTagRepository, amlCaseRepository, adminAuthService, approvalService);
    }

    public String approvalHeaderName() {
        return approvalService.approvalHeaderName();
    }

    public AdminCursorPage.CursorPage<ComplianceUserSummary> adminUsersPage(
            String auth, Long userId, String kycStatus, String tagCode, AuthPageQuery pageQuery) {
        authService.requireAdminPermission(auth, "admin.compliance.read");
        return usersPage(userId, kycStatus, tagCode, pageQuery);
    }

    public AdminComplianceUserDetail adminUser(String auth, long userId) {
        authService.requireAdminPermission(auth, "admin.compliance.read");
        return new AdminComplianceUserDetail(
                adminAuthService.adminUser(auth, userId),
                kyc(userId),
                kycDocumentService.findForUser(userId),
                riskTags(userId, null, 200),
                amlCases(userId, null, 200));
    }

    public AdminCursorPage.CursorPage<RiskTag> adminRiskTagsPage(
            String auth, Long userId, String status, AuthPageQuery pageQuery) {
        authService.requireAdminPermission(auth, "admin.compliance.read");
        return riskTagsPage(userId, status, pageQuery);
    }

    public AdminCursorPage.CursorPage<AmlCase> adminAmlCasesPage(
            String auth, Long userId, String status, AuthPageQuery pageQuery) {
        authService.requireAdminPermission(auth, "admin.compliance.read");
        return amlCasesPage(userId, status, pageQuery);
    }

    @Transactional
    public KycProfile adminUpsertKyc(
            String auth,
            long userId,
            KycUpdateRequest request,
            AdminRequestMetadata metadata,
            byte[] body) {
        JwtPrincipal principal =
                approvalService.requireWrite(
                        auth, "admin.compliance.write", "gateway-admin", metadata, body);
        adminAuthService.adminUser(auth, userId);
        return upsertKyc(userId, principal.userId(), request, Instant.now());
    }

    public List<CountryRepository.Country> countries(String auth) {
        authService.authenticateBearer(auth);
        return countries.enabled();
    }

    public void deleteKycDraft(String auth, long documentId) {
        kycDocumentService.deleteDraft(authService.authenticateBearer(auth).userId(), documentId);
    }

    public KycProfile userKyc(String auth) {
        return kycRepository.find(authService.authenticateBearer(auth).userId());
    }

    public KycProviderInfo userKycProviderInfo(String auth) {
        authService.authenticateBearer(auth);
        return new KycProviderInfo(
                kycProviders.selectedProvider(),
                kycProviders.simulationEnabled(),
                kycProviders.verificationOptions());
    }

    public KycProviderSession refreshUserKycSession(String auth) {
        long userId = authService.authenticateBearer(auth).userId();
        KycProfile profile = kycRepository.find(userId);
        Guards.rejectStateIf(
                profile == null
                        || !"PENDING".equals(profile.status())
                        || profile.provider() == null
                        || "SELF".equalsIgnoreCase(profile.provider()),
                "there is no active KYC provider session");
        return kycProviders.refreshSession(profile, kycRepository.providerRedirectUrl(userId));
    }

    public List<KycDocument> userKycDocuments(String auth) {
        return kycDocumentService.findForUser(authService.authenticateBearer(auth).userId());
    }

    public KycDocumentContent userKycDocument(String auth, long documentId) {
        KycDocument doc =
                kycDocumentService.requireForUser(
                        authService.authenticateBearer(auth).userId(), documentId);
        return new KycDocumentContent(doc, kycDocumentService.read(doc));
    }

    public List<KycDocument> adminKycDocuments(String auth, long userId) {
        authService.requireAdminPermission(auth, "admin.compliance.read");
        adminAuthService.adminUser(auth, userId);
        return kycDocumentService.findForUser(userId);
    }

    public KycDocumentContent adminKycDocument(String auth, long userId, long documentId) {
        JwtPrincipal principal = authService.requireAdminPermission(auth, "admin.compliance.read");
        KycDocument doc = kycDocumentService.requireForAdmin(userId, documentId);
        byte[] content;
        try {
            content = kycDocumentService.read(doc);
        } catch (RuntimeException ex) {
            try {
                recordDocumentAccess(
                        principal, userId, documentId, false, ex.getClass().getSimpleName());
            } catch (RuntimeException auditFailure) {
                if (auditFailure != ex) ex.addSuppressed(auditFailure);
            }
            throw ex;
        }
        recordDocumentAccess(principal, userId, documentId, true, null);
        return new KycDocumentContent(doc, content);
    }

    @Transactional
    public KycSubmissionResponse submitUserKyc(String auth, KycSubmissionRequest req) {
        long userId = authService.authenticateBearer(auth).userId();
        Guards.rejectIf(!countries.supported(req.country()), "select a supported country");
        Instant startedAt = Instant.now();
        KycProfile current = kycRepository.lockForSubmission(userId, startedAt);
        Guards.rejectStateIf(
                current != null
                        && ("PENDING".equals(current.status())
                                || ("VERIFIED".equals(current.status())
                                        && (current.expiresAt() == null
                                                || current.expiresAt().isAfter(startedAt)))),
                "verification is already pending or complete");
        Guards.rejectIf(
                !DOC_TYPES.contains(req.documentType()), "select a supported identity document");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        boolean hasDocs = req.documentIds() != null && !req.documentIds().isEmpty();
        if (hasDocs) {
            Guards.rejectIf(
                    req.documentExpiresOn() == null || req.documentExpiresOn().isBefore(today),
                    "identity document must not be expired");
            Guards.rejectIf(
                    "ID_CARD".equals(req.documentType())
                            && (req.documentIssuedOn() == null
                                    || req.documentIssuedOn().isAfter(today)
                                    || req.documentIssuedOn().isAfter(req.documentExpiresOn())),
                    "identity card issue date must be valid and before its expiry date");
            Guards.rejectIf(
                    ("STANDARD".equals(req.kycLevel()) || "ENHANCED".equals(req.kycLevel()))
                            && (req.addressIssuedOn() == null
                                    || req.addressIssuedOn().isBefore(today.minusMonths(3))
                                    || req.addressIssuedOn().isAfter(today)),
                    "address proof must be issued within the last three months");
        } else if ("SELF".equals(kycProviders.selectedProvider())) {
            throw new IllegalArgumentException("upload all required KYC documents");
        }
        List<KycDocument> docs =
                hasDocs
                        ? kycDocumentService.requireSubmissionDocuments(
                                userId,
                                req.documentIds(),
                                req.documentType(),
                                req.applicantType(),
                                req.kycLevel(),
                                req.faceVerificationStatus())
                        : List.of();
        KycProviderSession session = kycProviders.start(userId, req, docs);
        String prov = ComplianceValidation.provider(session.provider());
        var providerReq =
                new KycSubmissionRequest(
                        req.applicantType(),
                        req.kycLevel(),
                        req.country(),
                        req.documentType(),
                        prov,
                        ComplianceValidation.providerReference(prov, session.providerReference()),
                        req.submittedDocuments(),
                        "SELF".equals(session.provider())
                                ? req.faceVerificationStatus()
                                : "PENDING",
                        req.documentIds(),
                        req.documentExpiresOn(),
                        req.addressIssuedOn(),
                        req.documentIssuedOn());
        String submittedDocs =
                kycDocumentService.references(
                        docs,
                        req.documentExpiresOn(),
                        req.addressIssuedOn(),
                        req.documentIssuedOn());
        KycProfile profile =
                kycRepository.submit(userId, providerReq, submittedDocs, Instant.now());
        kycRepository.saveProviderSession(userId, session.redirectUrl(), startedAt);
        if (hasDocs && req.documentExpiresOn() != null) {
            kycRepository.updateExpiry(
                    userId,
                    req.documentExpiresOn().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant());
            profile = kycRepository.find(userId);
        }
        if (hasDocs) kycDocumentService.markSubmitted(userId, req.documentIds());
        return new KycSubmissionResponse(profile, session);
    }

    @Transactional
    public KycProfile applyProviderCallback(
            String provider, Map<String, String> headers, byte[] body) {
        KycProviderResult result =
                kycProviders
                        .verifyCallback(provider, headers, body)
                        .orElseThrow(() ->
                                new IllegalArgumentException("KYC callback could not be verified"));
        long userId;
        try {
            userId = Long.parseLong(result.externalUserId().replaceFirst(":BUSINESS$", ""));
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("KYC callback user reference is invalid", ex);
        }
        Guards.requireNonBlank(result.eventKey(), "provider event key is required");
        if (!providerEvents.record(provider, result.eventKey(), Instant.now()))
            return kycRepository.find(userId);
        KycProfile previous = kycRepository.findForUpdate(userId);
        Guards.rejectIf(
                previous == null
                        || !provider.equalsIgnoreCase(previous.provider())
                        || result.providerReference() == null
                        || !result.providerReference().equals(previous.providerReference()),
                "KYC callback does not match the current verification session");
        Guards.rejectIf(
                "SUMSUB".equalsIgnoreCase(provider)
                        && "BUSINESS".equals(previous.applicantType())
                                != result.externalUserId().endsWith(":BUSINESS"),
                "KYC callback applicant type does not match the current verification session");
        kycProviders.requireCallbackLevel(previous, result);
        Guards.rejectIf(
                result.occurredAt() == null
                        || result.occurredAt().isAfter(Instant.now().plusSeconds(300)),
                "KYC callback timestamp is invalid");
        if ((previous.reviewedByUserId() != null
                        && !"REJECTED".equals(result.status())
                        && !"EXPIRED".equals(result.status()))
                || (!"PENDING".equals(previous.status()) && "PENDING".equals(result.status()))
                || !kycRepository.acceptProviderEvent(userId, result.occurredAt())) return previous;
        if (result.evidenceExpiresAt() != null
                && (previous.expiresAt() == null
                        || result.evidenceExpiresAt().isBefore(previous.expiresAt()))) {
            kycRepository.updateExpiry(userId, result.evidenceExpiresAt());
            previous = kycRepository.findForUpdate(userId);
        }
        KycProfile updated =
                applyProviderResult(
                        previous,
                        provider,
                        result.status(),
                        result.rejectionReason(),
                        Instant.now());
        if (!kycProviders.simulationEnabled()) enqueueKycTransition(previous, updated);
        return updated;
    }

    @Transactional
    public KycProfile completeKycSimulation(String auth, String decision) {
        long userId = authService.authenticateBearer(auth).userId();
        Guards.rejectStateIf(!kycProviders.simulationEnabled(), "KYC simulation is disabled");
        if (!Set.of("APPROVED", "REJECTED", "MANUAL_REVIEW").contains(decision))
            throw new IllegalArgumentException(
                    "decision must be APPROVED, REJECTED or MANUAL_REVIEW");
        KycProfile previous = kycRepository.find(userId);
        String selected = kycProviders.selectedProvider();
        Guards.rejectStateIf(
                previous == null
                        || !selected.equalsIgnoreCase(previous.provider())
                        || !"PENDING".equals(previous.status()),
                "there is no pending simulated KYC session");
        String eventKey =
                "SIMULATION:"
                        + userId
                        + ":"
                        + Objects.toString(previous.providerReference(), "manual")
                        + ":"
                        + previous.updatedAt().toEpochMilli();
        Guards.rejectStateIf(
                !providerEvents.record(selected, eventKey, Instant.now()),
                "the simulated KYC result was already submitted");
        KycProfile locked = kycRepository.findForUpdate(userId);
        Guards.rejectStateIf(
                !Objects.equals(previous, locked),
                "the KYC session changed before its result was saved");
        String status =
                switch (decision) {
                    case "APPROVED" -> "VERIFIED";
                    case "REJECTED" -> "REJECTED";
                    default -> "PENDING";
                };
        return applyProviderResult(
                locked,
                selected,
                status,
                "REJECTED".equals(status) ? "Simulated provider rejection" : null,
                Instant.now());
    }

    private KycProfile applyProviderResult(
            KycProfile current,
            String provider,
            String rawStatus,
            String rejectionReason,
            Instant now) {
        String status = ComplianceValidation.kycStatus(rawStatus);
        Guards.rejectIf(!PROVIDER_STATUSES.contains(status), "provider KYC status is invalid");
        String faceStatus = current.faceVerificationStatus();
        if (!"NOT_REQUIRED".equals(faceStatus)) {
            faceStatus =
                    switch (status) {
                        case "VERIFIED" -> "VERIFIED";
                        case "REJECTED" -> "FAILED";
                        default -> faceStatus;
                    };
        }
        Instant expiry = current.expiresAt();
        if ("VERIFIED".equals(status)) {
            Instant validityEnd = now.plus(kycProviders.verificationValidity());
            if (expiry == null || expiry.isAfter(validityEnd)) expiry = validityEnd;
            if (!expiry.isAfter(now)) status = "EXPIRED";
        }
        return kycRepository.applyProviderResult(
                current.userId(),
                provider,
                status,
                "REJECTED".equals(status)
                        ? ComplianceValidation.blankToNull(rejectionReason)
                        : null,
                "PENDING".equals(status) ? null : now,
                faceStatus,
                now,
                expiry);
    }

    private void enqueueKycTransition(KycProfile previous, KycProfile updated) {
        if (previous != null
                && !previous.status().equals(updated.status())
                && ("VERIFIED".equals(updated.status()) || "REJECTED".equals(updated.status()))) {
            authPersistence
                    .user(updated.userId())
                    .map(AuthenticatedUser::email)
                    .filter(e -> Guards.hasText(e))
                    .ifPresent(email -> notifications.kycResult(updated, email));
        }
    }

    @Transactional
    public KycProfile upsertKyc(long userId, long adminUserId, KycUpdateRequest req, Instant now) {
        KycProfile prev = kycRepository.findForUpdate(userId);
        Guards.rejectIf(
                "REJECTED".equals(req.status()) && (Guards.isBlank(req.rejectionReason())),
                "a rejection reason is required");
        if ("VERIFIED".equals(req.status())) {
            Guards.rejectIf(
                    req.expiresAt() == null || !req.expiresAt().isAfter(now),
                    "verified KYC requires a future expiry date");
            Guards.rejectIf(
                    prev == null
                            || "NONE".equals(req.kycLevel())
                            || (!"SELF".equals(req.provider())
                                    && (Guards.isBlank(prev.providerReference()))),
                    "approval requires a submitted identity verification application");
            Guards.rejectIf(
                    "SELF".equals(req.provider()) && "[]".equals(prev.submittedDocuments()),
                    "manual approval requires submitted identity evidence");
            Guards.rejectIf(
                    !Objects.equals(prev.provider(), req.provider()),
                    "approval must use the provider of the submitted application");
            if ("SELF".equals(req.provider()))
                kycDocumentService.requireManualApprovalEvidence(
                        prev, req.documentType(), req.kycLevel());
            else if (!prev.kycLevel().equals(req.kycLevel())
                    || !Objects.equals(prev.providerReference(), req.providerReference()))
                throw new IllegalArgumentException(
                        "approval cannot change the level or session verified by the provider");
            Guards.rejectIf(
                    prev.expiresAt() != null && req.expiresAt().isAfter(prev.expiresAt()),
                    "approval expiry cannot exceed submitted identity evidence validity");
        }
        KycProfile updated = kycRepository.upsert(userId, adminUserId, req, now);
        enqueueKycTransition(prev, updated);
        return updated;
    }

    public void requireWithdrawalEligibility(long userId) {
        Instant restrictedUntil = authService.withdrawalRestrictedUntil(userId);
        if (restrictedUntil != null && restrictedUntil.isAfter(Instant.now()))
            throw new WithdrawalSecurityHoldException(restrictedUntil);
        if (riskTags(userId, "ACTIVE", 100).stream()
                .anyMatch(t ->
                        "HIGH".equalsIgnoreCase(t.severity())
                                || "CRITICAL".equalsIgnoreCase(t.severity())))
            throw new IllegalStateException(
                    "withdrawals are restricted by active account risk controls");
        if (amlCases(userId, null, 200).stream()
                .anyMatch(c -> OPEN_AML_STATUSES.contains(c.status().toUpperCase(Locale.ROOT))))
            throw new IllegalStateException(
                    "withdrawals are restricted by an open compliance case");
    }

    private void recordDocumentAccess(
            JwtPrincipal p, long userId, long docId, boolean success, String error) {
        adminAuditRepository.recordRequired(
                new AdminOperationRecord(
                        p.userId(),
                        p.username(),
                        p.roles(),
                        "gateway",
                        "GET",
                        "/api/v1/admin/compliance/users/" + userId + "/kyc/documents/" + docId,
                        null,
                        null,
                        null,
                        success ? 200 : 500,
                        null,
                        success,
                        error,
                        null,
                        null,
                        Instant.now()));
    }

    public AdminCursorPage.CursorPage<ComplianceUserSummary> usersPage(
            Long userId, String kycStatus, String tagCode, AuthPageQuery q) {
        return userProjectionRepository.usersPage(userId, kycStatus, tagCode, q);
    }

    public KycProfile kyc(long userId) {
        return kycRepository.find(userId);
    }

    @Transactional
    public RiskTag adminCreateRiskTag(
            String a, long u, RiskTagCreateRequest r, AdminRequestMetadata m, byte[] b) {
        return amlRiskService.adminCreateRiskTag(a, u, r, m, b);
    }

    @Transactional
    public RiskTag adminResolveRiskTag(String a, long id, AdminRequestMetadata m, byte[] b) {
        return amlRiskService.adminResolveRiskTag(a, id, m, b);
    }

    @Transactional
    public AmlCase adminCreateAmlCase(
            String a, long u, AmlCaseCreateRequest r, AdminRequestMetadata m, byte[] b) {
        return amlRiskService.adminCreateAmlCase(a, u, r, m, b);
    }

    @Transactional
    public AmlCase adminUpdateAmlCaseStatus(
            String a, long id, AmlCaseStatusUpdateRequest r, AdminRequestMetadata m, byte[] b) {
        return amlRiskService.adminUpdateAmlCaseStatus(a, id, r, m, b);
    }

    public List<RiskTag> riskTags(Long u, String s, int l) {
        return amlRiskService.riskTags(u, s, l);
    }

    public AdminCursorPage.CursorPage<RiskTag> riskTagsPage(Long u, String s, AuthPageQuery q) {
        return amlRiskService.riskTagsPage(u, s, q);
    }

    public RiskTag createRiskTag(long u, long a, RiskTagCreateRequest r, Instant now) {
        return amlRiskService.createRiskTag(u, a, r, now);
    }

    public RiskTag resolveRiskTag(long id, long a, Instant now) {
        return amlRiskService.resolveRiskTag(id, a, now);
    }

    public List<AmlCase> amlCases(Long u, String s, int l) {
        return amlRiskService.amlCases(u, s, l);
    }

    public AdminCursorPage.CursorPage<AmlCase> amlCasesPage(Long u, String s, AuthPageQuery q) {
        return amlRiskService.amlCasesPage(u, s, q);
    }

    public AmlCase createAmlCase(long u, long a, AmlCaseCreateRequest r, Instant now) {
        return amlRiskService.createAmlCase(u, a, r, now);
    }

    public AmlCase updateAmlCaseStatus(long id, long a, AmlCaseStatusUpdateRequest r, Instant now) {
        return amlRiskService.updateAmlCaseStatus(id, a, r, now);
    }

    public record AdminComplianceUserDetail(
            AuthenticatedUser user,
            KycProfile kyc,
            List<KycDocument> kycDocuments,
            List<RiskTag> riskTags,
            List<AmlCase> amlCases) {}

    public record KycDocumentContent(KycDocument document, byte[] content) {}

    public static class WithdrawalSecurityHoldException extends IllegalStateException {
        private final Instant restrictedUntil;

        public WithdrawalSecurityHoldException(Instant restrictedUntil) {
            super("withdrawals are temporarily restricted until " + restrictedUntil);
            this.restrictedUntil = restrictedUntil;
        }

        public Instant restrictedUntil() {
            return restrictedUntil;
        }
    }
}
