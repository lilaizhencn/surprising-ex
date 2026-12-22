package com.surprising.gateway.c2c;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.surprising.gateway.c2c.controller.C2cAdminController;
import com.surprising.gateway.c2c.controller.C2cMerchantController;
import com.surprising.gateway.c2c.model.C2cAdminReviewModels.ReportDecision;
import com.surprising.gateway.c2c.service.C2cAccessService;
import com.surprising.gateway.c2c.service.C2cAdminAccessService;
import com.surprising.gateway.c2c.service.C2cAdminMarketService;
import com.surprising.gateway.c2c.service.C2cAdminReviewService;
import com.surprising.gateway.c2c.service.C2cMerchantBondService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.ObjectMapper;

class C2cConfigurationValidationTest {
    private C2cAdminMarketService markets;
    private C2cMerchantBondService bonds;
    private C2cAdminController controller;
    private final C2cAdminReviewService review = mock(C2cAdminReviewService.class);
    private C2cMerchantController merchant;
    private ObjectMapper json;
    private MockHttpServletRequest http;

    @BeforeEach
    void setup() {
        markets = mock(C2cAdminMarketService.class);
        bonds = mock(C2cMerchantBondService.class);
        json = new ObjectMapper();
        http = new MockHttpServletRequest();
        var admin = mock(C2cAdminAccessService.class);
        var access = mock(C2cAccessService.class);
        when(access.user(any())).thenReturn(C2cHttpFixture.principal(12));
        controller =
                new C2cAdminController(
                        admin,
                        markets,
                        review,
                        null,
                        null,
                        json,
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.c2c.controller.C2cAdminRequestBinding
                                        .class));
        merchant =
                new C2cMerchantController(
                        bonds,
                        access,
                        admin,
                        json,
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.c2c.controller.C2cAdminRequestBinding
                                        .class));
    }

    @Test
    void reviewNormalizesOnlyTheDecisionAndPreservesTheOriginalBody() {
        var reportId = UUID.randomUUID();
        byte[] report = json.writeValueAsBytes(new ReportDecision("REVIEWED", "  已核实举报资料  "));
        byte[] appeal = json.writeValueAsBytes(new ReportDecision("APPROVE", "  已核实解除申请  "));
        controller.report("Bearer qa", reportId, report, http);
        controller.reviewBlacklistAppeal("Bearer qa", 12L, appeal, http);
        verify(review)
                .report(
                        eq("Bearer qa"),
                        any(),
                        same(report),
                        eq(reportId),
                        eq(new ReportDecision("REVIEWED", "已核实举报资料")));
        verify(review)
                .reviewBlacklistAppeal(
                        eq("Bearer qa"),
                        any(),
                        same(appeal),
                        eq(12L),
                        eq(new ReportDecision("APPROVE", "已核实解除申请")));
        byte[] invalid = json.writeValueAsBytes(new ReportDecision("APPROVE", "  短  "));
        assertThatThrownBy(() -> controller.reviewBlacklistAppeal("Bearer qa", 12L, invalid, http))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("管理原因");
        verifyNoMoreInteractions(review);
    }

    @Test
    void configurationJsonVersionAndRangesAreValidatedBeforeBusinessWrites() {
        assertThatThrownBy(() ->
                        controller.configure(
                                "Bearer qa", "null".getBytes(StandardCharsets.UTF_8), http))
                .isInstanceOf(IllegalArgumentException.class);
        for (var input :
                new C2cAdminController.ConfigurationInput[] {
                    new C2cAdminController.ConfigurationInput(
                            "1", true, 0, "Synthetic valid reason"),
                    new C2cAdminController.ConfigurationInput(
                            "01", true, 10, "Synthetic valid reason"),
                    new C2cAdminController.ConfigurationInput("1", true, 10, "bad")
                })
            assertThatThrownBy(() ->
                            controller.configure("Bearer qa", json.writeValueAsBytes(input), http))
                    .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(markets, bonds);
    }

    @Test
    void marketAmountsAndPaymentMethodCurrenciesAreParsedAtTheController() {
        var market =
                new C2cAdminController.MarketInput(
                        null,
                        "0",
                        "USDT",
                        "CNY",
                        2,
                        true,
                        "1e3",
                        "10000",
                        "1",
                        "100",
                        1000,
                        900,
                        5,
                        true,
                        100,
                        "Synthetic market validation");
        assertThatThrownBy(
                        () -> controller.market("Bearer qa", json.writeValueAsBytes(market), http))
                .isInstanceOf(IllegalArgumentException.class);
        var inverted =
                new C2cAdminController.MarketInput(
                        null,
                        "0",
                        "USDT",
                        "CNY",
                        2,
                        true,
                        "100",
                        "1",
                        "1",
                        "100",
                        1000,
                        900,
                        5,
                        true,
                        100,
                        "Synthetic inverted limits");
        assertThatThrownBy(() ->
                        controller.market("Bearer qa", json.writeValueAsBytes(inverted), http))
                .isInstanceOf(IllegalArgumentException.class);
        var method =
                new C2cAdminController.MethodInput(
                        "ALIPAY",
                        "1",
                        "Valid label",
                        true,
                        List.of("bad"),
                        false,
                        true,
                        "Synthetic method validation");
        assertThatThrownBy(
                        () -> controller.method("Bearer qa", json.writeValueAsBytes(method), http))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(markets, bonds);
    }

    @Test
    void depositIdentityAndPolicyFormatNeverReachTheBondServiceWhenInvalid() {
        assertThatThrownBy(() ->
                        merchant.deposit(
                                "Bearer qa", new C2cMerchantController.Deposit(null, "1", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        merchant.deposit(
                                "Bearer qa",
                                new C2cMerchantController.Deposit(UUID.randomUUID(), "0", null)))
                .isInstanceOf(IllegalArgumentException.class);
        var policy =
                new C2cMerchantController.Policy("1", "USDT", "1e2", "Synthetic policy validation");
        assertThatThrownBy(
                        () -> merchant.configure("Bearer qa", json.writeValueAsBytes(policy), http))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        merchant.configure(
                                "Bearer qa", "null".getBytes(StandardCharsets.UTF_8), http))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(markets, bonds);
    }
}
