package com.surprising.gateway.provider.auth.controller;

import static com.surprising.gateway.provider.controller.GatewayControllerSupport.run;
import static com.surprising.gateway.provider.utils.KycDocumentFormats.*;

import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.repository.CountryRepository;
import com.surprising.gateway.provider.auth.service.*;
import com.surprising.gateway.provider.auth.utils.ComplianceValidation;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.exception.GatewayExceptions.*;
import com.surprising.gateway.provider.model.GatewayModels.KycDocumentUpload;
import com.surprising.gateway.provider.service.KycDocumentRecognitionService;
import com.surprising.gateway.provider.service.KycDocumentService;
import com.surprising.trading.api.utils.Guards;
import jakarta.validation.Valid;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/compliance")
public class UserComplianceController {
    private final ComplianceService complianceService;
    private final AuthService authService;
    private final KycDocumentService documents;
    private final KycDocumentRecognitionService documentRecognition;
    private final GatewayProperties properties;

    public UserComplianceController(
            ComplianceService complianceService,
            AuthService authService,
            KycDocumentService documents,
            GatewayProperties properties) {
        this(complianceService, authService, documents, null, properties);
    }

    @Autowired
    public UserComplianceController(
            ComplianceService complianceService,
            AuthService authService,
            KycDocumentService documents,
            @Autowired(required = false) KycDocumentRecognitionService documentRecognition,
            GatewayProperties properties) {
        this.complianceService = complianceService;
        this.authService = authService;
        this.documents = documents;
        this.documentRecognition = documentRecognition;
        this.properties = properties;
    }

    @GetMapping("/countries")
    public List<CountryRepository.Country> countries(@RequestHeader("Authorization") String auth) {
        return run(
                HttpStatus.UNAUTHORIZED,
                HttpStatus.FORBIDDEN,
                () -> complianceService.countries(auth));
    }

    @DeleteMapping("/kyc/documents/{documentId}")
    public ResponseEntity<Void> deleteDraft(
            @RequestHeader("Authorization") String auth, @PathVariable long documentId) {
        try {
            return run(
                    HttpStatus.UNAUTHORIZED,
                    HttpStatus.CONFLICT,
                    () -> {
                        complianceService.deleteKycDraft(auth, documentId);
                        return ResponseEntity.noContent().build();
                    });
        } catch (KycDocumentNotFoundException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    @GetMapping("/kyc")
    public KycProfile kyc(@RequestHeader("Authorization") String auth) {
        return run(
                HttpStatus.UNAUTHORIZED,
                HttpStatus.FORBIDDEN,
                () -> complianceService.userKyc(auth));
    }

    @GetMapping("/kyc/provider")
    public KycProviderInfo kycProvider(@RequestHeader("Authorization") String auth) {
        return run(
                HttpStatus.UNAUTHORIZED, null, () -> complianceService.userKycProviderInfo(auth));
    }

    @PostMapping("/kyc")
    public KycSubmissionResponse submitKyc(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody KycSubmissionRequest req) {
        return run(() ->
                complianceService.submitUserKyc(auth, ComplianceRequestBinding.submission(req)));
    }

    @PostMapping("/kyc/simulation/complete")
    public KycProfile completeKycSimulation(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody KycSimulationRequest req) {
        return run(() ->
                complianceService.completeKycSimulation(
                        auth, req.decision().trim().toUpperCase(Locale.ROOT)));
    }

    @PostMapping("/kyc/session/refresh")
    public KycProviderSession refreshKycSession(@RequestHeader("Authorization") String auth) {
        return run(
                HttpStatus.UNAUTHORIZED,
                HttpStatus.FORBIDDEN,
                () -> complianceService.refreshUserKycSession(auth));
    }

    @PostMapping(value = "/kyc/webhooks/{provider}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> providerWebhook(
            @PathVariable String provider,
            @RequestHeader HttpHeaders headers,
            @RequestBody byte[] body) {
        return run(
                HttpStatus.UNAUTHORIZED,
                HttpStatus.SERVICE_UNAVAILABLE,
                () -> {
                    complianceService.applyProviderCallback(
                            ComplianceValidation.provider(provider),
                            headers.toSingleValueMap(),
                            body);
                    return ResponseEntity.ok().build();
                });
    }

    @PostMapping(value = "/kyc/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> uploadKycDocument(
            @RequestHeader("Authorization") String auth,
            @RequestParam("documentType") String documentType,
            @RequestPart("file") MultipartFile file) {
        try {
            long userId = authService.authenticateBearer(auth).userId();
            String type = normalizeDocumentType(documentType);
            Guards.rejectIf(file == null || file.isEmpty(), "KYC document file is required");
            byte[] content = file.getBytes();
            Guards.rejectIf(
                    content.length == 0
                            || content.length > properties.getKycDocuments().getMaxFileSizeBytes(),
                    "KYC document file size is invalid");
            String contentType = detectedContentType(content);
            String declared = normalizeContentType(file.getContentType());
            Guards.rejectIf(
                    declared != null
                            && !"application/octet-stream".equals(declared)
                            && !contentType.equals(declared),
                    "KYC document content type does not match file content");
            String ext = extension(contentType);
            String safeName = safeFilename(file.getOriginalFilename(), ext);
            KycDocument uploaded =
                    documents.upload(
                            userId,
                            new KycDocumentUpload(type, content, contentType, safeName, ext));
            KycDocumentRecognitionService.RecognizedDocument recognized =
                    documentRecognition == null
                            ? null
                            : documentRecognition.recognize(type, safeName, contentType, content);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("documentId", uploaded.documentId());
            payload.put("userId", uploaded.userId());
            payload.put("documentType", uploaded.documentType());
            payload.put("originalFilename", uploaded.originalFilename());
            payload.put("contentType", uploaded.contentType());
            payload.put("fileSize", uploaded.fileSize());
            payload.put("sha256", uploaded.sha256());
            payload.put("status", uploaded.status());
            payload.put("createdAt", uploaded.createdAt());
            payload.put("deletedAt", uploaded.deletedAt());
            if (recognized != null) {
                payload.put("recognized", recognized);
            }
            return payload;
        } catch (IOException ex) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "KYC document file cannot be read", ex);
        } catch (KycDocumentStorageUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), ex);
        } catch (KycDocumentStorageException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }
    }

    @GetMapping("/kyc/documents")
    public List<KycDocument> kycDocuments(@RequestHeader("Authorization") String auth) {
        return run(
                HttpStatus.UNAUTHORIZED,
                HttpStatus.FORBIDDEN,
                () -> complianceService.userKycDocuments(auth));
    }

    @GetMapping("/kyc/documents/{documentId}")
    public ResponseEntity<byte[]> kycDocument(
            @RequestHeader("Authorization") String auth, @PathVariable long documentId) {
        return run(
                HttpStatus.UNAUTHORIZED,
                HttpStatus.FORBIDDEN,
                () ->
                        ComplianceRequestBinding.documentResponse(
                                () -> complianceService.userKycDocument(auth, documentId)));
    }
}
