package com.surprising.gateway.provider.auth;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.surprising.gateway.provider.auth.repository.GatewayUserMfaRepository;
import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class GatewayUserMfaRepositoryTest {
    @Test
    void disablingClearsVerifiedStateSoNextEnrollmentMustRotateTheSecret() {
        var client = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, org.mockito.Mockito.RETURNS_SELF);
        when(client.sql(any(String.class))).thenReturn(statement);

        GatewayUserMfaRepository repository = new GatewayUserMfaRepository(client);
        Instant now = Instant.parse("2026-10-06T12:00:00Z");

        repository.disable(7L, now);

        verify(client).sql(contains("verified_at = NULL"));
        verify(statement).params(Timestamp.from(now), 7L);
        verify(statement).update();
    }
}
