package com.surprising.gateway.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.gateway.provider.auth.controller.UserComplianceController;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.repository.KycDocumentRepository;
import com.surprising.gateway.provider.auth.service.AuthService;
import com.surprising.gateway.provider.auth.service.ComplianceService;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.exception.GatewayExceptions.*;
import com.surprising.gateway.provider.storage.KycDocumentStorageService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.ObjectMapper;

class KycDocumentServiceTest {

    @Test
    void storesPdfAfterCheckingTheFileSignature(@TempDir Path tempDir) throws Exception {
        GatewayProperties properties = filesystemProperties(tempDir);
        KycDocumentRepository repository = mock(KycDocumentRepository.class);
        KycDocumentStorageService storage = new KycDocumentStorageService(properties);
        KycDocumentService service =
                new KycDocumentService(
                        repository,
                        storage,
                        properties,
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        byte[] pdf = "%PDF-1.7".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        when(repository.insert(
                        anyLong(),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyLong(),
                        anyString(),
                        anyString(),
                        any()))
                .thenReturn(
                        new KycDocument(
                                10L,
                                7L,
                                "PASSPORT",
                                "passport.pdf",
                                "application/pdf",
                                pdf.length,
                                sha256(pdf),
                                "UPLOADED",
                                Instant.now(),
                                null));

        KycDocument document =
                controller(service, properties)
                        .uploadKycDocument(
                                "Bearer user",
                                "PASSPORT",
                                new MockMultipartFile(
                                        "file", "passport.pdf", "application/pdf", pdf));

        assertThat(document.documentType()).isEqualTo("PASSPORT");
        try (java.util.stream.Stream<Path> files = Files.walk(tempDir)) {
            assertThat(files.filter(Files::isRegularFile).count()).isEqualTo(1);
        }
        verify(repository)
                .insert(
                        anyLong(),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyLong(),
                        anyString(),
                        anyString(),
                        any());
    }

    @Test
    void rejectsContentTypeSpoofingBeforeWriting(@TempDir Path tempDir) {
        GatewayProperties properties = filesystemProperties(tempDir);
        KycDocumentRepository repository = mock(KycDocumentRepository.class);
        KycDocumentService service =
                new KycDocumentService(
                        repository,
                        new KycDocumentStorageService(properties),
                        properties,
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));

        assertThatThrownBy(() ->
                        controller(service, properties)
                                .uploadKycDocument(
                                        "Bearer user",
                                        "PASSPORT",
                                        new MockMultipartFile(
                                                "file",
                                                "passport.png",
                                                "image/png",
                                                "%PDF-1.7".getBytes())))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("content type");

        verify(repository, never())
                .insert(
                        anyLong(),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyLong(),
                        anyString(),
                        anyString(),
                        any());
    }

    @Test
    void requiresOwnedDocumentsAndMatchesRequestedType() {
        GatewayProperties properties = new GatewayProperties();
        KycDocumentRepository repository = mock(KycDocumentRepository.class);
        KycDocumentService service =
                new KycDocumentService(
                        repository,
                        mock(KycDocumentStorageService.class),
                        properties,
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        KycDocument document =
                new KycDocument(
                        10L,
                        7L,
                        "PASSPORT",
                        "passport.pdf",
                        "application/pdf",
                        8L,
                        "a".repeat(64),
                        "UPLOADED",
                        Instant.now(),
                        null);
        when(repository.findOwnedForSubmission(7L, List.of(10L))).thenReturn(List.of(document));

        assertThat(service.requireSubmissionDocuments(7L, List.of(10L), "PASSPORT"))
                .containsExactly(document);
        assertThatThrownBy(() -> service.requireSubmissionDocuments(7L, List.of(10L), "ID_CARD"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not match");
    }

    @Test
    void requiresEvidenceForSelectedKycProfile() {
        GatewayProperties properties = new GatewayProperties();
        KycDocumentRepository repository = mock(KycDocumentRepository.class);
        KycDocumentService service =
                new KycDocumentService(
                        repository,
                        mock(KycDocumentStorageService.class),
                        properties,
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        List<KycDocument> documents =
                List.of(document(10L, "PASSPORT"), document(11L, "ADDRESS_PROOF"));
        when(repository.findOwnedForSubmission(7L, List.of(10L, 11L))).thenReturn(documents);
        when(repository.findOwnedForSubmission(7L, List.of(10L)))
                .thenReturn(List.of(documents.getFirst()));

        assertThat(
                        service.requireSubmissionDocuments(
                                7L,
                                List.of(10L, 11L),
                                "PASSPORT",
                                "INDIVIDUAL",
                                "STANDARD",
                                "NOT_REQUIRED"))
                .containsExactlyElementsOf(documents);
        assertThatThrownBy(() ->
                        service.requireSubmissionDocuments(
                                7L,
                                List.of(10L),
                                "PASSPORT",
                                "INDIVIDUAL",
                                "STANDARD",
                                "NOT_REQUIRED"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("address proof");
    }

    @Test
    void requiresBusinessAndFaceEvidenceWhenSelected() {
        GatewayProperties properties = new GatewayProperties();
        KycDocumentRepository repository = mock(KycDocumentRepository.class);
        KycDocumentService service =
                new KycDocumentService(
                        repository,
                        mock(KycDocumentStorageService.class),
                        properties,
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        List<Long> ids = List.of(10L, 11L, 12L, 13L);
        when(repository.findOwnedForSubmission(7L, ids))
                .thenReturn(
                        List.of(
                                document(10L, "PASSPORT"), document(11L, "ADDRESS_PROOF"),
                                document(12L, "BUSINESS_LICENSE"), document(13L, "FACE_IMAGE")));

        assertThat(
                        service.requireSubmissionDocuments(
                                7L, ids, "PASSPORT", "BUSINESS", "ENHANCED", "PENDING"))
                .hasSize(4);
    }

    @Test
    void identityCardRequiresFrontBackAndHoldingPhoto() {
        KycDocumentRepository repository = mock();
        KycDocumentService service =
                new KycDocumentService(
                        repository,
                        mock(),
                        new GatewayProperties(),
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        List<Long> ids = List.of(10L, 11L, 12L, 13L);
        List<KycDocument> complete =
                List.of(
                        document(10L, "ID_CARD_FRONT"),
                        document(11L, "ID_CARD_BACK"),
                        document(12L, "ID_CARD_SELFIE"),
                        document(13L, "ADDRESS_PROOF"));
        when(repository.findOwnedForSubmission(7L, ids)).thenReturn(complete);
        assertThat(
                        service.requireSubmissionDocuments(
                                7L, ids, "ID_CARD", "INDIVIDUAL", "ENHANCED", "PENDING"))
                .hasSize(4);
        when(repository.findOwnedForSubmission(7L, List.of(10L, 11L)))
                .thenReturn(complete.subList(0, 2));
        assertThatThrownBy(
                        () -> service.requireSubmissionDocuments(7L, List.of(10L, 11L), "ID_CARD"))
                .hasMessageContaining("ID_CARD_SELFIE");
    }

    @Test
    void deletingDraftRequiresOwnershipAndUnsubmittedState() {
        KycDocumentRepository repository = mock();
        KycDocumentService service =
                new KycDocumentService(
                        repository,
                        mock(),
                        new GatewayProperties(),
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        assertThatThrownBy(() -> service.deleteDraft(8L, 10L))
                .isInstanceOf(KycDocumentNotFoundException.class);
        verify(repository, never()).deleteDraft(8L, 10L);
        when(repository.findForUser(7L, 10L)).thenReturn(document(10L, "PASSPORT"));
        assertThatThrownBy(() -> service.deleteDraft(7L, 10L))
                .hasMessageContaining("only unsubmitted");
        when(repository.deleteDraft(7L, 10L)).thenReturn(1);
        service.deleteDraft(7L, 10L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {"DRIVING_LICENSE", "RESIDENCE_PERMIT"})
    void cardDocumentsRequireBothSidesAndSeparateAddressEvidence(String type) {
        KycDocumentRepository repository = mock();
        KycDocumentService service =
                new KycDocumentService(
                        repository,
                        mock(),
                        new GatewayProperties(),
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        List<Long> ids = List.of(10L, 11L);
        when(repository.findOwnedForSubmission(7L, ids))
                .thenReturn(List.of(document(10L, type + "_FRONT"), document(11L, type + "_BACK")));
        assertThat(
                        service.requireSubmissionDocuments(
                                7L, ids, type, "INDIVIDUAL", "BASIC", "NOT_REQUIRED"))
                .hasSize(2);
        assertThatThrownBy(() ->
                        service.requireSubmissionDocuments(
                                7L, ids, type, "INDIVIDUAL", "STANDARD", "NOT_REQUIRED"))
                .hasMessageContaining("address proof");
        when(repository.findOwnedForSubmission(7L, List.of(10L)))
                .thenReturn(List.of(document(10L, type + "_FRONT")));
        assertThatThrownBy(() -> service.requireSubmissionDocuments(7L, List.of(10L), type))
                .hasMessageContaining(type + "_BACK");
        when(repository.findOwnedForSubmission(7L, ids))
                .thenReturn(
                        List.of(document(10L, type + "_FRONT"), document(11L, "ADDRESS_PROOF")));
        assertThatThrownBy(() -> service.requireSubmissionDocuments(7L, ids, type))
                .hasMessageContaining(type + "_BACK");
    }

    private UserComplianceController controller(
            KycDocumentService documents, GatewayProperties properties) {
        var auth = mock(AuthService.class);
        when(auth.authenticateBearer("Bearer user"))
                .thenReturn(
                        new JwtPrincipal(
                                7L, "user", "NORMAL", List.of(), Instant.now().plusSeconds(60)));
        return new UserComplianceController(
                mock(ComplianceService.class), auth, documents, properties);
    }

    private KycDocument document(long id, String type) {
        return new KycDocument(
                id,
                7L,
                type,
                type.toLowerCase() + ".pdf",
                "application/pdf",
                8L,
                "a".repeat(64),
                "UPLOADED",
                Instant.now(),
                null);
    }

    @Test
    void storageRemainsUnavailableUntilExplicitlyEnabled() {
        GatewayProperties properties = new GatewayProperties();
        KycDocumentStorageService storage = new KycDocumentStorageService(properties);

        assertThatThrownBy(() ->
                        storage.store("kyc/7/test.pdf", "%PDF-1".getBytes(), "application/pdf"))
                .isInstanceOf(KycDocumentStorageUnavailableException.class);
    }

    private GatewayProperties filesystemProperties(Path root) {
        GatewayProperties properties = new GatewayProperties();
        GatewayProperties.KycDocuments documents = new GatewayProperties.KycDocuments();
        documents.setEnabled(true);
        documents.setType("filesystem");
        documents.setRootPath(root.toString());
        properties.setKycDocuments(documents);
        return properties;
    }

    private String sha256(byte[] content) throws Exception {
        return HexFormat.of()
                .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
    }
}
