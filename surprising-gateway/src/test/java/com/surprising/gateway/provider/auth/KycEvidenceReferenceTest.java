package com.surprising.gateway.provider.auth;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.repository.ComplianceKycRepository;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.service.KycDocumentService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

class KycEvidenceReferenceTest {
    private static ComplianceKycRepository submissionRepository() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(
                        contains("INSERT INTO gateway_user_kyc_profiles"),
                        any(RowMapper.class),
                        any(Object[].class)))
                .thenReturn(
                        List.of(
                                mock(
                                        com.surprising.gateway.provider.auth.model.AuthModels
                                                .KycProfile.class)));
        return new ComplianceKycRepository(JdbcClient.create(jdbc));
    }

    @Test
    void storesIdentityCardIssueAndExpiryDatesWithItsEvidence() {
        var service =
                new KycDocumentService(
                        mock(),
                        mock(),
                        new GatewayProperties(),
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        var document =
                new KycDocument(
                        1,
                        42,
                        "ID_CARD_FRONT",
                        "front.png",
                        "image/png",
                        10,
                        "hash",
                        "UPLOADED",
                        Instant.now(),
                        null);

        String references =
                service.references(
                        List.of(document),
                        LocalDate.parse("2031-01-01"),
                        null,
                        LocalDate.parse("2020-02-03"));

        assertThat(references)
                .contains("\"documentIssuedOn\":\"2020-02-03\"")
                .contains("\"documentExpiresOn\":\"2031-01-01\"");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {"DRIVING_LICENSE", "RESIDENCE_PERMIT"})
    void persistsAdditionalIdentityEvidence(String type) {
        var repository = submissionRepository();
        var request =
                new KycSubmissionRequest(
                        "INDIVIDUAL",
                        "BASIC",
                        "SG",
                        type,
                        "SELF",
                        null,
                        null,
                        "NOT_REQUIRED",
                        List.of(1L, 2L));
        assertThatCode(() ->
                        repository.submit(
                                42,
                                request,
                                "[{\"type\":\""
                                        + type
                                        + "_FRONT\",\"reference\":\"document:1\"},{\"type\":\""
                                        + type
                                        + "_BACK\",\"reference\":\"document:2\"}]",
                                Instant.now()))
                .doesNotThrowAnyException();
    }

    @Test
    void persistsSeparatedIdentityCardEvidenceWithDates() {
        var repository = submissionRepository();
        var request =
                new KycSubmissionRequest(
                        "INDIVIDUAL",
                        "STANDARD",
                        "SG",
                        "ID_CARD",
                        "SELF",
                        null,
                        null,
                        "NOT_REQUIRED",
                        List.of(1L, 2L, 3L, 4L));
        String references =
                """
                [{"type":"ID_CARD_FRONT","reference":"document:1","documentExpiresOn":"2030-01-01"},
                 {"type":"ID_CARD_BACK","reference":"document:2"},
                 {"type":"ID_CARD_SELFIE","reference":"document:3"},
                 {"type":"ADDRESS_PROOF","reference":"document:4","addressIssuedOn":"2026-10-01"}]
                """;
        assertThatCode(() -> repository.submit(42, request, references, Instant.now()))
                .doesNotThrowAnyException();
        var service =
                new KycDocumentService(
                        mock(),
                        mock(),
                        new GatewayProperties(),
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        var invalid =
                new KycDocument(
                        1,
                        42,
                        "UNKNOWN",
                        "unknown.png",
                        "image/png",
                        10,
                        "hash",
                        "UPLOADED",
                        Instant.now(),
                        null);
        assertThatThrownBy(() -> service.references(List.of(invalid)))
                .hasMessageContaining("type or reference is invalid");
    }

    @Test
    void generatedEvidenceEnforcesCountAndSerializedLength() {
        var service =
                new KycDocumentService(
                        mock(),
                        mock(),
                        new GatewayProperties(),
                        new ObjectMapper(),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.service.UploadContentScanner
                                        .class));
        var document =
                new KycDocument(
                        1,
                        42,
                        "PASSPORT",
                        "passport.png",
                        "image/png",
                        10,
                        "hash",
                        "UPLOADED",
                        Instant.now(),
                        null);
        assertThatCode(() -> service.references(java.util.Collections.nCopies(10, document)))
                .doesNotThrowAnyException();
        var oversized =
                new KycDocument(
                        1,
                        42,
                        "PASSPORT",
                        "passport.png",
                        "image/png",
                        10,
                        "x".repeat(8000),
                        "UPLOADED",
                        Instant.now(),
                        null);
        assertThatThrownBy(() -> service.references(List.of(oversized)))
                .hasMessage("submittedDocuments must be a JSON array");
        assertThatThrownBy(() -> service.references(java.util.Collections.nCopies(11, document)))
                .hasMessageContaining("at most 10 items");
    }
}
