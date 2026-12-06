package com.surprising.gateway.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.account.api.model.GatewayAccountModels.BalanceAdjustmentRequest;
import com.surprising.account.provider.service.AccountCommandGateway;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.repository.CustodyWalletWebhookRepository;
import com.surprising.product.api.ProductLine;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CustodyWalletWebhookServiceTest {

    private final GatewayProperties properties = new GatewayProperties();
    private final CustodyWalletWebhookRepository repository =
            mock(CustodyWalletWebhookRepository.class);
    private final com.surprising.asset.service.AssetConfigurationService assets =
            mock(com.surprising.asset.service.AssetConfigurationService.class);
    private final CustodyWithdrawalService withdrawalService = mock(CustodyWithdrawalService.class);
    private final AccountCommandGateway accountCommands = mock(AccountCommandGateway.class);
    private final GatewayProductServices products = mock(GatewayProductServices.class);
    private final CustodyWalletWebhookService service =
            new CustodyWalletWebhookService(
                    properties,
                    repository,
                    withdrawalService,
                    products,
                    new ObjectMapper(),
                    assets);

    @BeforeEach
    void setUp() {
        GatewayProperties.CustodyWallet wallet = properties.getCustodyWallet();
        wallet.setEnabled(true);
        wallet.setWebhookSecret("webhook-secret");
        when(products.service(ProductLine.SPOT, AccountCommandGateway.class))
                .thenReturn(accountCommands);
    }

    @Test
    void preservesNumericDepositAmountBeforeConvertingToAccountingUnits() {
        byte[] body =
                ("{\"id\":\"precision-event\",\"type\":\"DEPOSIT.CONFIRMED\",\"data\":{"
                     + "\"subject\":\"user:42\",\"asset\":\"USDT\",\"availableAmount\":100000000000.000001}}")
                        .getBytes(StandardCharsets.UTF_8);
        long timestamp = Instant.now().getEpochSecond();
        when(repository.claim(eq("precision-event"), eq("DEPOSIT.CONFIRMED"), any(), any()))
                .thenReturn(CustodyWalletWebhookRepository.ClaimResult.CLAIMED);
        when(assets.amountUnits("USDT", "100000000000.000001"))
                .thenReturn(100_000_000_000_000_001L);

        service.handle(
                "precision-event",
                "DEPOSIT.CONFIRMED",
                Long.toString(timestamp),
                service.signature(
                        "webhook-secret", "precision-event", "DEPOSIT.CONFIRMED", timestamp, body),
                body);

        verify(accountCommands)
                .adjustBalance(
                        eq(
                                new BalanceAdjustmentRequest(
                                        42L,
                                        "USDT",
                                        100_000_000_000_000_001L,
                                        "custody-wallet:precision-event:deposit.confirmed",
                                        "custody wallet DEPOSIT.CONFIRMED")),
                        isNull(),
                        isNull());
    }

    @Test
    void verifiesSignatureAndPostsConfirmedDepositToSpotAccount() {
        byte[] body =
                ("{\"id\":\"event-1\",\"type\":\"DEPOSIT.CONFIRMED\",\"data\":{"
                     + "\"subject\":\"user:42\",\"asset\":\"USDT\",\"availableAmount\":\"1.25\"}}")
                        .getBytes(StandardCharsets.UTF_8);
        long timestamp = Instant.now().getEpochSecond();
        when(repository.claim(eq("event-1"), eq("DEPOSIT.CONFIRMED"), any(), any()))
                .thenReturn(CustodyWalletWebhookRepository.ClaimResult.CLAIMED);
        when(assets.amountUnits("USDT", "1.25")).thenReturn(1_250_000L);
        service.handle(
                "event-1",
                "DEPOSIT.CONFIRMED",
                Long.toString(timestamp),
                service.signature(
                        "webhook-secret", "event-1", "DEPOSIT.CONFIRMED", timestamp, body),
                body);

        verify(accountCommands)
                .adjustBalance(
                        eq(
                                new BalanceAdjustmentRequest(
                                        42L,
                                        "USDT",
                                        1_250_000L,
                                        "custody-wallet:event-1:deposit.confirmed",
                                        "custody wallet DEPOSIT.CONFIRMED")),
                        isNull(),
                        isNull());
        verify(repository).markProcessed(eq("event-1"), any());
    }

    @Test
    void rejectsInvalidSignatureBeforeClaimingEvent() {
        byte[] body =
                "{\"type\":\"DEPOSIT.CONFIRMED\",\"data\":{}}".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() ->
                        service.handle(
                                "event-1",
                                "DEPOSIT.CONFIRMED",
                                Long.toString(Instant.now().getEpochSecond()),
                                "v1=bad",
                                body))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature");
    }

    @Test
    void verifiesAndEchoesSignedWebhookChallenge() {
        byte[] body =
                ("{\"id\":\"challenge-1\",\"type\":\"WEBHOOK.VERIFICATION\","
                                + "\"data\":{\"challenge\":\"test-challenge\"}}")
                        .getBytes(StandardCharsets.UTF_8);
        long timestamp = Instant.now().getEpochSecond();

        assertThat(
                        service.verificationChallenge(
                                "challenge-1",
                                "WEBHOOK.VERIFICATION",
                                Long.toString(timestamp),
                                service.signature(
                                        "webhook-secret",
                                        "challenge-1",
                                        "WEBHOOK.VERIFICATION",
                                        timestamp,
                                        body),
                                body))
                .containsExactly(Map.entry("challenge", "test-challenge"));
        verify(repository, org.mockito.Mockito.never()).claim(any(), any(), any(), any());
    }

    @Test
    void rejectsInvalidWebhookChallengeSignature() {
        byte[] body =
                ("{\"id\":\"challenge-1\",\"type\":\"WEBHOOK.VERIFICATION\","
                                + "\"data\":{\"challenge\":\"test-challenge\"}}")
                        .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() ->
                        service.verificationChallenge(
                                "challenge-1",
                                "WEBHOOK.VERIFICATION",
                                Long.toString(Instant.now().getEpochSecond()),
                                "v1=bad",
                                body))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature");
    }

    @Test
    void rejectsHeaderIdentityThatDoesNotMatchSignedPayload() {
        byte[] body =
                "{\"id\":\"event-1\",\"type\":\"DEPOSIT.CONFIRMED\",\"data\":{}}"
                        .getBytes(StandardCharsets.UTF_8);
        long timestamp = Instant.now().getEpochSecond();

        assertThatThrownBy(() ->
                        service.handle(
                                "event-2",
                                "DEPOSIT.CONFIRMED",
                                Long.toString(timestamp),
                                service.signature(
                                        "webhook-secret",
                                        "event-2",
                                        "DEPOSIT.CONFIRMED",
                                        timestamp,
                                        body),
                                body))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("event id");
        verify(repository, org.mockito.Mockito.never()).claim(any(), any(), any(), any());
    }

    @Test
    void rejectsNonNormalizedIdentityHeadersBeforeClaimingEvent() {
        byte[] body =
                "{\"id\":\"event-1\",\"type\":\"DEPOSIT.CONFIRMED\",\"data\":{}}"
                        .getBytes(StandardCharsets.UTF_8);
        long timestamp = Instant.now().getEpochSecond();

        assertThatThrownBy(() ->
                        service.handle(
                                "event-1 ",
                                "DEPOSIT.CONFIRMED",
                                Long.toString(timestamp),
                                service.signature(
                                        "webhook-secret",
                                        "event-1",
                                        "DEPOSIT.CONFIRMED",
                                        timestamp,
                                        body),
                                body))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("normalized");
        verify(repository, org.mockito.Mockito.never()).claim(any(), any(), any(), any());
    }

    @Test
    void rejectsIdentityWhitespaceInsideSignedBody() {
        byte[] body =
                "{\"id\":\"event-1 \",\"type\":\"DEPOSIT.CONFIRMED\",\"data\":{}}"
                        .getBytes(StandardCharsets.UTF_8);
        long timestamp = Instant.now().getEpochSecond();

        assertThatThrownBy(() ->
                        service.handle(
                                "event-1",
                                "DEPOSIT.CONFIRMED",
                                Long.toString(timestamp),
                                service.signature(
                                        "webhook-secret",
                                        "event-1",
                                        "DEPOSIT.CONFIRMED",
                                        timestamp,
                                        body),
                                body))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("event id");
        verify(repository, org.mockito.Mockito.never()).claim(any(), any(), any(), any());
    }

    @Test
    void dispatchesWithdrawalWebhookToTheWithdrawalStateMachine() {
        byte[] body =
                ("{\"id\":\"withdrawal-event-1\",\"type\":\"WITHDRAWAL.CONFIRMED\","
                     + "\"data\":{\"withdrawalId\":\"wallet-withdrawal-1\","
                     + "\"externalReference\":\"custody-wallet-withdrawal:withdraw-1\"}}")
                        .getBytes(StandardCharsets.UTF_8);
        long timestamp = Instant.now().getEpochSecond();
        when(repository.claim(eq("withdrawal-event-1"), eq("WITHDRAWAL.CONFIRMED"), any(), any()))
                .thenReturn(CustodyWalletWebhookRepository.ClaimResult.CLAIMED);

        service.handle(
                "withdrawal-event-1",
                "WITHDRAWAL.CONFIRMED",
                Long.toString(timestamp),
                service.signature(
                        "webhook-secret",
                        "withdrawal-event-1",
                        "WITHDRAWAL.CONFIRMED",
                        timestamp,
                        body),
                body);

        verify(withdrawalService)
                .handleWebhook(eq("withdrawal-event-1"), eq("WITHDRAWAL.CONFIRMED"), any());
        verify(repository).markProcessed(eq("withdrawal-event-1"), any());
    }
}
