package com.surprising.gateway.provider.auth;

import com.surprising.gateway.provider.auth.repository.GatewayUserMfaRepository;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import com.surprising.jpa.JpaSqlOperations;

class GatewayUserMfaRepositoryTest {
    @Test
    void disablingClearsVerifiedStateSoNextEnrollmentMustRotateTheSecret() {
        JpaSqlOperations jdbc = mock(JpaSqlOperations.class);
        GatewayUserMfaRepository repository = new GatewayUserMfaRepository(jdbc);
        Instant now = Instant.parse("2026-10-06T12:00:00Z");

        repository.disable(7L, now);

        verify(jdbc).update(contains("verified_at = NULL"), eq(Timestamp.from(now)), eq(7L));
    }
}
