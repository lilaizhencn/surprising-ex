package com.surprising.gateway.provider.interceptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.gateway.provider.auth.state.UserState;
import com.surprising.gateway.provider.interceptor.GatewayAccessSupport.GatewayIdentity;
import com.surprising.product.api.ProductLine;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class SubAccountApiSecurityTest {

    @Test
    void enforceBodyUserIdOwnershipRejectsMismatchedRootAndBatchUserIds() {
        var subIdentity = new GatewayIdentity("16", "sub1", "sub1@test.com", List.of(), false);

        // Matching userId is allowed
        GatewayDirectAccessFilter.enforceBodyUserIdOwnership(
                "{\"userId\":16,\"instrumentId\":\"604\"}".getBytes(StandardCharsets.UTF_8),
                subIdentity);

        // Spoofed master userId in root body is rejected with 403
        assertThatThrownBy(
                        () ->
                                GatewayDirectAccessFilter.enforceBodyUserIdOwnership(
                                        "{\"userId\":5,\"instrumentId\":\"604\"}"
                                                .getBytes(StandardCharsets.UTF_8),
                                        subIdentity))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("userId does not match authenticated user");

        // Spoofed userId inside batch orders[] is rejected with 403
        assertThatThrownBy(
                        () ->
                                GatewayDirectAccessFilter.enforceBodyUserIdOwnership(
                                        "{\"orders\":[{\"userId\":16},{\"userId\":5}]}"
                                                .getBytes(StandardCharsets.UTF_8),
                                        subIdentity))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("userId does not match authenticated user");
    }

    @Test
    void userStateEnforcesSpotVsContractSubAccountPermissionsAndFrozenState() {
        var spotOnlySub =
                new UserState(
                        16L,
                        "sub-spot",
                        "sub@test.com",
                        "Sub Spot",
                        Instant.now(),
                        "NORMAL",
                        List.of(),
                        List.of(),
                        Set.of(),
                        Set.of(),
                        true,
                        false,
                        "ACTIVE",
                        "TRADE_SPOT",
                        5L);
        assertThat(spotOnlySub.isSubAccount()).isTrue();
        assertThat(spotOnlySub.allowsProductLineTrade(ProductLine.SPOT)).isTrue();
        assertThat(spotOnlySub.allowsProductLineTrade(ProductLine.LINEAR_PERPETUAL)).isFalse();
        assertThat(spotOnlySub.allowsProductLineTrade(ProductLine.OPTION)).isFalse();

        var frozenSub =
                new UserState(
                        17L,
                        "sub-frozen",
                        "sub2@test.com",
                        "Sub Frozen",
                        Instant.now(),
                        "NORMAL",
                        List.of(),
                        List.of(),
                        Set.of(),
                        Set.of(),
                        true,
                        false,
                        "FROZEN",
                        "TRADE_SPOT,TRADE_CONTRACT",
                        5L);
        assertThat(frozenSub.subAccountFrozen()).isTrue();
        assertThat(frozenSub.allowsProductLineTrade(ProductLine.SPOT)).isFalse();
        assertThat(frozenSub.allowsProductLineTrade(ProductLine.LINEAR_PERPETUAL)).isFalse();
    }
}
