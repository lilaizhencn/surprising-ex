package com.surprising.gateway.provider.auth.controller;

import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.service.ComplianceService;
import com.surprising.gateway.provider.auth.utils.ComplianceValidation;
import com.surprising.gateway.provider.exception.GatewayExceptions.*;
import java.util.function.Supplier;
import org.springframework.http.*;
import org.springframework.web.server.ResponseStatusException;

/** 合规 HTTP 输入格式绑定与文档响应包装。 */
public final class ComplianceRequestBinding {
    private ComplianceRequestBinding() {}

    public static KycUpdateRequest review(KycUpdateRequest r) {
        String provider = ComplianceValidation.provider(r.provider());
        return new KycUpdateRequest(
                ComplianceValidation.kycLevel(r.kycLevel()),
                ComplianceValidation.kycStatus(r.status()),
                ComplianceValidation.country(r.country()),
                ComplianceValidation.blankToNull(r.documentType()),
                provider,
                ComplianceValidation.providerReference(provider, r.providerReference()),
                ComplianceValidation.blankToNull(r.rejectionReason()),
                r.expiresAt());
    }

    public static KycSubmissionRequest submission(KycSubmissionRequest r) {
        return new KycSubmissionRequest(
                ComplianceValidation.applicantType(r.applicantType()),
                ComplianceValidation.kycLevel(r.kycLevel()),
                ComplianceValidation.country(r.country()),
                ComplianceValidation.blankToNull(r.documentType()),
                r.provider(),
                r.providerReference(),
                r.submittedDocuments(),
                ComplianceValidation.faceStatus(r.faceVerificationStatus()),
                r.documentIds(),
                r.documentExpiresOn(),
                r.addressIssuedOn(),
                r.documentIssuedOn());
    }

    public static RiskTagCreateRequest riskTag(RiskTagCreateRequest r) {
        return new RiskTagCreateRequest(
                ComplianceValidation.tagCode(r.tagCode()),
                ComplianceValidation.severity(r.severity()),
                ComplianceValidation.blankToNull(r.source()),
                ComplianceValidation.requiredText(r.reason(), "reason"));
    }

    public static AmlCaseCreateRequest amlCase(AmlCaseCreateRequest r) {
        return new AmlCaseCreateRequest(
                ComplianceValidation.amlStatus(r.status()),
                ComplianceValidation.riskScore(r.riskScore()),
                ComplianceValidation.blankToNull(r.source()),
                ComplianceValidation.requiredText(r.summary(), "summary"),
                r.assignedAdminUserId());
    }

    public static AmlCaseStatusUpdateRequest amlStatus(AmlCaseStatusUpdateRequest r) {
        return new AmlCaseStatusUpdateRequest(
                ComplianceValidation.amlStatus(r.status()),
                r.riskScore() == null ? null : ComplianceValidation.riskScore(r.riskScore()));
    }

    static ResponseEntity<byte[]> documentResponse(
            Supplier<ComplianceService.KycDocumentContent> loader) {
        try {
            var content = loader.get();
            MediaType mediaType = MediaType.parseMediaType(content.document().contentType());
            String ext =
                    MediaType.APPLICATION_PDF.includes(mediaType)
                            ? ".pdf"
                            : MediaType.IMAGE_PNG.includes(mediaType) ? ".png" : ".jpg";
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .contentLength(content.content().length)
                    .header(
                            HttpHeaders.CONTENT_DISPOSITION,
                            "inline; filename=\"kyc-document-"
                                    + content.document().documentId()
                                    + ext
                                    + "\"")
                    .body(content.content());
        } catch (KycDocumentNotFoundException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        } catch (KycDocumentStorageException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
        }
    }
}
