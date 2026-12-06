package com.surprising.gateway.provider.service;

import static com.surprising.gateway.provider.utils.KycDocumentFormats.normalizeDocumentType;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.repository.KycDocumentRepository;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.exception.GatewayExceptions.*;
import com.surprising.gateway.provider.model.GatewayModels.KycDocumentUpload;
import com.surprising.gateway.provider.storage.KycDocumentStorageService;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.*;

@Service
public class KycDocumentService {
    private final KycDocumentRepository repository;
    private final KycDocumentStorageService storage;
    private final GatewayProperties properties;
    private final ObjectMapper objectMapper;
    private final GatewayRequestLimits limits;
    private final UploadContentScanner scanner;

    public KycDocumentService(
            KycDocumentRepository repository,
            KycDocumentStorageService storage,
            GatewayProperties properties,
            ObjectMapper objectMapper,
            GatewayRequestLimits limits,
            UploadContentScanner scanner) {
        this.repository = repository;
        this.storage = storage;
        this.properties = properties;
        this.objectMapper =
                com.surprising.gateway.provider.support.JsonMappers.orDefault(objectMapper);
        this.limits = limits;
        this.scanner = scanner;
    }

    public KycDocument upload(long userId, KycDocumentUpload upload) {
        Guards.rejectIf(userId <= 0, "user id must be positive");
        byte[] content = upload.content();
        limits.checkUpload(userId, content.length);
        com.surprising.gateway.provider.utils.KycDocumentFormats.validateImageDimensions(
                content, upload.contentType());
        scanner.scan(content);
        String type = upload.documentType();
        String contentType = upload.contentType();
        String extension = upload.extension();
        String objectKey =
                KycDocumentStorageService.objectKey(
                        properties.getKycDocuments().getPrefix(), userId, extension);
        String sha256 = sha256(content);
        String filename = upload.filename();
        storage.store(objectKey, content, contentType);
        try {
            return repository.insert(
                    userId,
                    type,
                    filename,
                    contentType,
                    content.length,
                    sha256,
                    objectKey,
                    java.time.Instant.now());
        } catch (RuntimeException ex) {
            try {
                storage.delete(objectKey);
            } catch (RuntimeException cleanupFailure) {
                ex.addSuppressed(cleanupFailure);
            }
            throw ex;
        }
    }

    public void deleteDraft(long userId, long documentId) {
        requireForUser(userId, documentId);
        Guards.rejectStateIf(
                repository.deleteDraft(userId, documentId) != 1,
                "only unsubmitted documents can be deleted");
    }

    public List<KycDocument> findForUser(long userId) {
        return repository.findForUser(userId);
    }

    public KycDocument requireForUser(long userId, long documentId) {
        KycDocument document = repository.findForUser(userId, documentId);
        if (document == null) {
            throw new KycDocumentNotFoundException("KYC document not found");
        }
        return document;
    }

    public KycDocument requireForAdmin(long userId, long documentId) {
        KycDocument document = repository.findForAdmin(userId, documentId);
        if (document == null) {
            throw new KycDocumentNotFoundException("KYC document not found");
        }
        return document;
    }

    public byte[] read(KycDocument document) {
        byte[] content =
                storage.read(repository.objectKey(document.userId(), document.documentId()));
        if (!sha256(content).equals(document.sha256())) {
            throw new KycDocumentStorageException("KYC document integrity check failed");
        }
        return content;
    }

    public List<KycDocument> requireSubmissionDocuments(
            long userId, List<Long> documentIds, String documentType) {
        return requireSubmissionDocuments(userId, documentIds, documentType, null, null, null);
    }

    public List<KycDocument> requireSubmissionDocuments(
            long userId,
            List<Long> documentIds,
            String documentType,
            String applicantType,
            String kycLevel,
            String faceVerificationStatus) {
        Guards.rejectIf(
                Guards.isEmpty(documentIds), "upload KYC documents before submitting verification");
        List<KycDocument> documents = repository.findOwnedForSubmission(userId, documentIds);
        Guards.rejectIf(
                documents.size() != documentIds.size(),
                "KYC document does not belong to the current user or is unavailable");
        String requestedType = normalizeDocumentType(documentType);
        if ("ID_CARD".equals(requestedType)) {
            for (String required : List.of("ID_CARD_FRONT", "ID_CARD_BACK", "ID_CARD_SELFIE")) {
                if (documents.stream()
                        .noneMatch(document -> required.equals(document.documentType()))) {
                    throw new IllegalArgumentException(
                            "KYC document does not match: missing " + required);
                }
            }
        } else if (Set.of("DRIVING_LICENSE", "RESIDENCE_PERMIT").contains(requestedType)) {
            for (String side : List.of("_FRONT", "_BACK")) {
                if (documents.stream()
                        .noneMatch(document ->
                                (requestedType + side).equals(document.documentType()))) {
                    throw new IllegalArgumentException(
                            "KYC document does not match: missing " + requestedType + side);
                }
            }
        } else if (documents.stream()
                .noneMatch(document -> requestedType.equals(document.documentType()))) {
            throw new IllegalArgumentException(
                    "KYC document type does not match submitted verification");
        }
        requireProfileDocuments(documents, applicantType, kycLevel, faceVerificationStatus);
        return documents;
    }

    private void requireProfileDocuments(
            List<KycDocument> documents,
            String applicantType,
            String kycLevel,
            String faceVerificationStatus) {
        if (applicantType == null && kycLevel == null && faceVerificationStatus == null) {
            return;
        }
        String normalizedApplicantType = normalizeProfileValue(applicantType, "applicantType");
        Guards.rejectIf(
                !Set.of("INDIVIDUAL", "BUSINESS").contains(normalizedApplicantType),
                "applicantType must be INDIVIDUAL or BUSINESS");
        String normalizedKycLevel = normalizeProfileValue(kycLevel, "kycLevel");
        if (!Set.of("BASIC", "STANDARD", "ENHANCED").contains(normalizedKycLevel)) {
            throw new IllegalArgumentException("kycLevel must be BASIC, STANDARD or ENHANCED");
        }
        String normalizedFaceStatus =
                Guards.isBlank(faceVerificationStatus)
                        ? "NOT_REQUIRED"
                        : normalizeProfileValue(faceVerificationStatus, "faceVerificationStatus");
        Guards.rejectIf(
                !Set.of("NOT_REQUIRED", "PENDING").contains(normalizedFaceStatus),
                "faceVerificationStatus may only be NOT_REQUIRED or PENDING");
        boolean identity =
                documents.stream()
                        .anyMatch(document ->
                                Set.of(
                                                "ID_CARD_FRONT",
                                                "PASSPORT",
                                                "DRIVING_LICENSE_FRONT",
                                                "RESIDENCE_PERMIT_FRONT")
                                        .contains(document.documentType()));
        Guards.rejectIf(!identity, "an identity document is required for KYC");
        if ("BUSINESS".equals(normalizedApplicantType)
                && documents.stream()
                        .noneMatch(
                                document -> "BUSINESS_LICENSE".equals(document.documentType()))) {
            throw new IllegalArgumentException("a business license is required for business KYC");
        }
        if (Set.of("STANDARD", "ENHANCED").contains(normalizedKycLevel)
                && documents.stream()
                        .noneMatch(document -> "ADDRESS_PROOF".equals(document.documentType()))) {
            throw new IllegalArgumentException("an address proof is required for this KYC level");
        }
        Guards.rejectIf(
                "ENHANCED".equals(normalizedKycLevel) && !"PENDING".equals(normalizedFaceStatus),
                "enhanced KYC requires face verification");
        if ("PENDING".equals(normalizedFaceStatus)
                && documents.stream()
                        .noneMatch(document ->
                                Set.of("FACE_IMAGE", "ID_CARD_SELFIE")
                                        .contains(document.documentType()))) {
            throw new IllegalArgumentException(
                    "a face image is required when face verification is enabled");
        }
    }

    /** 审核只能使用本次已提交的证据；草稿或上次申请的材料不能据此提升级别。 */
    public void requireManualApprovalEvidence(
            KycProfile profile, String documentType, String level) {
        try {
            JsonNode references = objectMapper.readTree(profile.submittedDocuments());
            Guards.rejectIf(
                    !references.isArray() || references.isEmpty(),
                    "manual approval requires submitted identity evidence");
            java.util.ArrayList<Long> ids = new java.util.ArrayList<>();
            for (JsonNode reference : references) {
                String value = reference.path("reference").asString("");
                Guards.rejectIf(
                        !value.startsWith("document:"),
                        "manual approval evidence reference is invalid");
                ids.add(Long.parseLong(value.substring("document:".length())));
            }
            requireSubmissionDocuments(
                    profile.userId(),
                    ids,
                    documentType,
                    profile.applicantType(),
                    level,
                    "ENHANCED".equals(level) ? "PENDING" : "NOT_REQUIRED");
        } catch (tools.jackson.core.JacksonException | NumberFormatException ex) {
            throw new IllegalArgumentException("manual approval evidence is invalid", ex);
        }
    }

    private String normalizeProfileValue(String value, String field) {
        Guards.requireNonBlank(value, field + " is required");
        return value.trim().toUpperCase(Locale.ROOT);
    }

    public String references(List<KycDocument> documents) {
        return references(documents, null, null);
    }

    public String references(
            List<KycDocument> documents,
            java.time.LocalDate expiresOn,
            java.time.LocalDate issuedOn) {
        return references(documents, expiresOn, issuedOn, null);
    }

    public String references(
            List<KycDocument> documents,
            java.time.LocalDate expiresOn,
            java.time.LocalDate addressIssuedOn,
            java.time.LocalDate documentIssuedOn) {
        try {
            return validateReferences(
                    objectMapper.writeValueAsString(
                            documents.stream()
                                    .map(document ->
                                            Map.of(
                                                    "type",
                                                    document.documentType(),
                                                    "reference",
                                                    "document:" + document.documentId(),
                                                    "sha256",
                                                    document.sha256(),
                                                    "documentExpiresOn",
                                                    expiresOn == null ? "" : expiresOn.toString(),
                                                    "documentIssuedOn",
                                                    document.documentType().startsWith("ID_CARD_")
                                                                    && documentIssuedOn != null
                                                            ? documentIssuedOn.toString()
                                                            : "",
                                                    "addressIssuedOn",
                                                    "ADDRESS_PROOF".equals(document.documentType())
                                                                    && addressIssuedOn != null
                                                            ? addressIssuedOn.toString()
                                                            : ""))
                                    .toList()));
        } catch (JacksonException ex) {
            throw new IllegalStateException("KYC document references cannot be serialized", ex);
        }
    }

    public void markSubmitted(long userId, List<Long> documentIds) {
        int updated = repository.markSubmitted(userId, documentIds);
        Guards.rejectStateIf(
                updated != documentIds.size(),
                "KYC document submission state could not be updated");
    }

    private String sha256(byte[] content) {
        return com.surprising.gateway.provider.support.Sha256Digests.hex(content);
    }

    private String validateReferences(String value) {
        String normalized = Guards.isBlank(value) ? "[]" : value.trim();
        try {
            JsonNode parsed = objectMapper.readTree(normalized);
            Guards.rejectIf(
                    parsed == null || !parsed.isArray(), "submittedDocuments must be a JSON array");
            Guards.rejectIf(parsed.size() > 10, "submittedDocuments may contain at most 10 items");
            Set<String> allowedTypes =
                    Set.of(
                            "DRIVING_LICENSE",
                            "DRIVING_LICENSE_FRONT",
                            "DRIVING_LICENSE_BACK",
                            "RESIDENCE_PERMIT",
                            "RESIDENCE_PERMIT_FRONT",
                            "RESIDENCE_PERMIT_BACK",
                            "ID_CARD",
                            "ID_CARD_FRONT",
                            "ID_CARD_BACK",
                            "ID_CARD_SELFIE",
                            "PASSPORT",
                            "ADDRESS_PROOF",
                            "BUSINESS_LICENSE",
                            "FACE_IMAGE");
            for (JsonNode document : parsed) {
                Guards.rejectIf(!document.isObject(), "each submitted document must be an object");
                JsonNode type = document.get("type");
                JsonNode reference = document.get("reference");
                String normalizedType =
                        type == null ? "" : type.asString("").trim().toUpperCase(Locale.ROOT);
                String normalizedReference = reference == null ? "" : reference.asString("").trim();
                Guards.rejectIf(
                        !allowedTypes.contains(normalizedType)
                                || normalizedReference.isBlank()
                                || normalizedReference.length() > 240,
                        "submitted document type or reference is invalid");
            }
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("submittedDocuments must be valid JSON", ex);
        }
        Guards.rejectIf(normalized.length() > 8000, "submittedDocuments must be a JSON array");
        return normalized;
    }
}
