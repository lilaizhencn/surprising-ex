package com.surprising.gateway.provider.service;

import static com.surprising.gateway.provider.utils.KycDocumentFormats.normalizeDocumentType;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.repository.KycDocumentRepository;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.exception.GatewayExceptions.*;
import com.surprising.gateway.provider.model.GatewayModels.KycDocumentUpload;
import com.surprising.gateway.provider.storage.KycDocumentStorageService;
import com.surprising.gateway.provider.support.ImageDimensions;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.gateway.provider.utils.KycDocumentFormats;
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
        if (upload.contentType().startsWith("image/")) {
            try {
                ImageDimensions.validate(
                        content, "invalid KYC image", "KYC image dimensions exceed limit");
            } catch (java.io.IOException invalid) {
                throw new IllegalArgumentException("invalid KYC image");
            }
        }
        scanner.scan(content);
        String type = upload.documentType();
        String contentType = upload.contentType();
        String extension = upload.extension();
        String objectKey =
                KycDocumentStorageService.objectKey(
                        properties.getKycDocuments().getPrefix(), userId, extension);
        String sha256 = Sha256Digests.hex(content);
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
        if (!Sha256Digests.hex(content).equals(document.sha256())) {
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
        List<String> missing = new ArrayList<>();
        if ("ID_CARD".equals(requestedType)) {
            for (String required : List.of("ID_CARD_FRONT", "ID_CARD_BACK", "ID_CARD_SELFIE")) {
                if (documents.stream()
                        .noneMatch(document -> required.equals(document.documentType()))) {
                    missing.add(slotDisplayName(required));
                }
            }
        } else if (Set.of("DRIVING_LICENSE", "RESIDENCE_PERMIT").contains(requestedType)) {
            for (String side : List.of("_FRONT", "_BACK")) {
                String expected = requestedType + side;
                if (documents.stream()
                        .noneMatch(document -> expected.equals(document.documentType()))) {
                    missing.add(slotDisplayName(expected));
                }
            }
        } else if (documents.stream()
                .noneMatch(document -> requestedType.equals(document.documentType()))) {
            missing.add(slotDisplayName(requestedType));
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(
                    "KYC document does not match — 资料不完整，请补充上传：" + String.join("、", missing));
        }
        requireProfileDocuments(documents, applicantType, kycLevel, faceVerificationStatus);
        return documents;
    }

    private static String slotDisplayName(String slot) {
        String label =
                switch (slot) {
                    case "ID_CARD_FRONT" -> "身份证人像面";
                    case "ID_CARD_BACK" -> "身份证国徽面";
                    case "ID_CARD_SELFIE" -> "手持身份证照";
                    case "PASSPORT" -> "护照个人信息页";
                    case "DRIVING_LICENSE_FRONT" -> "驾驶证正页";
                    case "DRIVING_LICENSE_BACK" -> "驾驶证副页";
                    case "RESIDENCE_PERMIT_FRONT" -> "居住证正面";
                    case "RESIDENCE_PERMIT_BACK" -> "居住证背面";
                    case "BUSINESS_LICENSE" -> "企业营业执照";
                    case "ADDRESS_PROOF" -> "地址证明";
                    case "FACE_IMAGE" -> "人脸正面照";
                    default -> "";
                };
        return label.isEmpty() ? slot : label + " (" + slot + ")";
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
        Guards.rejectIf(documents.size() > 10, "submittedDocuments may contain at most 10 items");
        for (var document : documents) {
            Guards.rejectIf(
                    !KycDocumentFormats.isDocumentType(document.documentType()),
                    "submitted document type or reference is invalid");
        }
        try {
            String references =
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
                                    .toList());
            Guards.rejectIf(references.length() > 8000, "submittedDocuments must be a JSON array");
            return references;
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
}
