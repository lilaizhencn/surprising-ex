package com.surprising.gateway.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.account.api.model.GatewayAccountModels.BalanceAdjustmentRequest;
import com.surprising.account.provider.service.AccountCommandGateway;
import com.surprising.gateway.provider.client.CustodyWalletClient;
import com.surprising.gateway.provider.client.WithdrawalValuationClient;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.model.CustodyWithdrawalModels;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.repository.CustodyWithdrawalRepository;
import com.surprising.product.api.ProductLine;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;

class CustodyWithdrawalServiceTest {
    private final com.surprising.asset.service.AssetConfigurationService assets =
            Mockito.mock(com.surprising.asset.service.AssetConfigurationService.class);

    @org.junit.jupiter.api.BeforeEach
    void quoteMetadata() {
        when(assets.withdrawalQuote("USDT", "ETH", "25"))
                .thenReturn(
                        new com.surprising.asset.service.AssetConfigurationService.WithdrawalQuote(
                                "USDT",
                                "ETH",
                                "25",
                                25_000_000L,
                                "0",
                                0L,
                                "25",
                                25_000_000L,
                                1,
                                0L));
    }

    @Test
    void unknownCustodyResponseKeepsFundsInBroadcastUnknownWithoutRefund() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord record = record(withdrawalId, "PROCESSING");
        when(assets.amountUnits("USDT", "25")).thenReturn(25_000_000L);
        when(valuationClient.toUsdt("USDT", new BigDecimal("25"))).thenReturn(new BigDecimal("25"));
        when(states.createOrGet(any()))
                .thenReturn(new CustodyWithdrawalModels.CreateResult(record, true));
        when(states.markDebited(eq(withdrawalId), any()))
                .thenReturn(record(withdrawalId, "DEBITED"));
        when(walletClient.createWithdrawal(
                        eq(42L), any(), eq("custody-wallet-withdrawal:withdraw-unknown")))
                .thenThrow(new IllegalStateException("custody request timed out"));

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        assertThatThrownBy(() -> service.submit(42L, "withdraw-unknown", request()))
                .isInstanceOf(CustodyWithdrawalService.WithdrawalUnknownException.class);
        verify(states)
                .markBroadcastUnknown(eq(withdrawalId), any(), eq("custody request timed out"));
        verify(spotAccountClient, never())
                .adjustBalance(
                        Mockito.argThat(req ->
                                req != null
                                        && req.userId() == 42L
                                        && "USDT".equals(req.asset())
                                        && req.amountUnits() == 25_000_000L
                                        && "custody-wallet-withdrawal:withdraw-unknown:refund"
                                                .equals(req.referenceId())),
                        any(),
                        any());
    }

    @Test
    void concurrentSubmissionThatAlreadyPersistedDoesNotDowngradeToBroadcastUnknown() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord processing =
                record(withdrawalId, "PROCESSING", "withdraw-concurrent");
        CustodyWithdrawalModels.WithdrawalRecord debited =
                record(withdrawalId, "DEBITED", "withdraw-concurrent");
        CustodyWithdrawalModels.WithdrawalRecord submitted =
                record(withdrawalId, "SUBMITTED", "withdraw-concurrent");
        when(assets.amountUnits("USDT", "25")).thenReturn(25_000_000L);
        when(valuationClient.toUsdt("USDT", new BigDecimal("25"))).thenReturn(new BigDecimal("25"));
        when(states.createOrGet(any()))
                .thenReturn(new CustodyWithdrawalModels.CreateResult(processing, true));
        when(states.markDebited(eq(withdrawalId), any())).thenReturn(debited);
        when(walletClient.createWithdrawal(
                        eq(42L), any(), eq("custody-wallet-withdrawal:withdraw-concurrent")))
                .thenReturn(
                        Map.of(
                                "id",
                                "wallet-concurrent",
                                "externalReference",
                                "custody-wallet-withdrawal:withdraw-concurrent",
                                "chain",
                                "ETH",
                                "assetSymbol",
                                "USDT",
                                "toAddress",
                                "0xrecipient",
                                "amount",
                                "25",
                                "fundingSource",
                                "TENANT_POOL",
                                "subject",
                                "user:42"));
        when(states.markSubmitted(eq(withdrawalId), any(), eq("wallet-concurrent")))
                .thenThrow(new IllegalStateException("already submitted"));
        when(repository.find(withdrawalId)).thenReturn(submitted);

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        assertThat(service.submit(42L, "withdraw-concurrent", request()).status())
                .isEqualTo("SUBMITTED");
        verify(states, never()).markBroadcastUnknown(any(), any(), any());
    }

    @Test
    void timeoutAfterConcurrentSubmissionDoesNotDowngradeToBroadcastUnknown() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord processing =
                record(withdrawalId, "PROCESSING", "withdraw-timeout-race");
        CustodyWithdrawalModels.WithdrawalRecord debited =
                record(withdrawalId, "DEBITED", "withdraw-timeout-race");
        CustodyWithdrawalModels.WithdrawalRecord submitted =
                record(withdrawalId, "SUBMITTED", "withdraw-timeout-race");
        when(assets.amountUnits("USDT", "25")).thenReturn(25_000_000L);
        when(valuationClient.toUsdt("USDT", new BigDecimal("25"))).thenReturn(new BigDecimal("25"));
        when(states.createOrGet(any()))
                .thenReturn(new CustodyWithdrawalModels.CreateResult(processing, true));
        when(states.markDebited(eq(withdrawalId), any())).thenReturn(debited);
        when(walletClient.createWithdrawal(
                        eq(42L), any(), eq("custody-wallet-withdrawal:withdraw-timeout-race")))
                .thenThrow(new IllegalStateException("custody request timed out"));
        when(states.markBroadcastUnknown(eq(withdrawalId), any(), eq("custody request timed out")))
                .thenThrow(new IllegalStateException("already submitted"));
        when(repository.find(withdrawalId)).thenReturn(submitted);

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        assertThat(service.submit(42L, "withdraw-timeout-race", request()).status())
                .isEqualTo("SUBMITTED");
        verify(states)
                .markBroadcastUnknown(eq(withdrawalId), any(), eq("custody request timed out"));
    }

    @Test
    void localSubmissionStateConflictDoesNotBecomeBroadcastUnknown() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord processing =
                record(withdrawalId, "PROCESSING", "withdraw-local-conflict");
        CustodyWithdrawalModels.WithdrawalRecord debited =
                record(withdrawalId, "DEBITED", "withdraw-local-conflict");
        when(assets.amountUnits("USDT", "25")).thenReturn(25_000_000L);
        when(valuationClient.toUsdt("USDT", new BigDecimal("25"))).thenReturn(new BigDecimal("25"));
        when(states.createOrGet(any()))
                .thenReturn(new CustodyWithdrawalModels.CreateResult(processing, true));
        when(states.markDebited(eq(withdrawalId), any())).thenReturn(debited);
        when(walletClient.createWithdrawal(
                        eq(42L), any(), eq("custody-wallet-withdrawal:withdraw-local-conflict")))
                .thenReturn(
                        Map.of(
                                "id",
                                "wallet-local-conflict",
                                "externalReference",
                                "custody-wallet-withdrawal:withdraw-local-conflict",
                                "chain",
                                "ETH",
                                "assetSymbol",
                                "USDT",
                                "toAddress",
                                "0xrecipient",
                                "amount",
                                "25",
                                "fundingSource",
                                "TENANT_POOL",
                                "subject",
                                "user:42"));
        when(states.markSubmitted(eq(withdrawalId), any(), eq("wallet-local-conflict")))
                .thenThrow(new IllegalStateException("invalid local status"));
        when(repository.find(withdrawalId)).thenReturn(debited);

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        assertThatThrownBy(() -> service.submit(42L, "withdraw-local-conflict", request()))
                .isInstanceOf(IllegalStateException.class);
        verify(states, never()).markBroadcastUnknown(any(), any(), any());
    }

    @Test
    void unverifiedCustodyRejectionNeverAuthorizesARefund() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord record =
                record(withdrawalId, "PROCESSING", "withdraw-rejected");
        when(assets.amountUnits("USDT", "25")).thenReturn(25_000_000L);
        when(valuationClient.toUsdt("USDT", new BigDecimal("25"))).thenReturn(new BigDecimal("25"));
        when(states.createOrGet(any()))
                .thenReturn(new CustodyWithdrawalModels.CreateResult(record, true));
        when(states.markDebited(eq(withdrawalId), any()))
                .thenReturn(record(withdrawalId, "DEBITED", "withdraw-rejected"));
        when(states.markRefundPending(eq(withdrawalId), any()))
                .thenReturn(record(withdrawalId, "REFUND_PENDING", "withdraw-rejected"));
        when(walletClient.createWithdrawal(
                        eq(42L), any(), eq("custody-wallet-withdrawal:withdraw-rejected")))
                .thenThrow(
                        new CustodyWalletClient.CustodyWalletRejectedException(
                                "rejected", 400, null));

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        assertThatThrownBy(() -> service.submit(42L, "withdraw-rejected", request()))
                .isInstanceOf(CustodyWithdrawalService.WithdrawalUnknownException.class);
        verify(spotAccountClient, never())
                .adjustBalance(
                        eq(
                                new BalanceAdjustmentRequest(
                                        42L,
                                        "USDT",
                                        25_000_000L,
                                        "custody-wallet-withdrawal:withdraw-rejected:refund",
                                        "custody wallet withdrawal rejected refund")),
                        any(),
                        any());
        verify(states, never())
                .markRefunded(eq(withdrawalId), any(), eq("custody wallet rejected withdrawal"));
    }

    @Test
    void retryingSameIdempotencyKeyDoesNotCreateAnotherWithdrawalIntent() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord record = record(withdrawalId, "SUBMITTED");
        when(assets.amountUnits("USDT", "25")).thenReturn(25_000_000L);
        when(valuationClient.toUsdt("USDT", new BigDecimal("25"))).thenReturn(new BigDecimal("25"));
        when(states.createOrGet(any()))
                .thenReturn(new CustodyWithdrawalModels.CreateResult(record, false));

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        CustodyWithdrawalService.WithdrawalResponse response =
                service.submit(42L, "withdraw-retry", request());

        assertThat(response.status()).isEqualTo("SUBMITTED");
        verify(spotAccountClient, never())
                .adjustBalance(any(BalanceAdjustmentRequest.class), any(), any());
        verify(walletClient, never()).createWithdrawal(any(Long.class), any(), any());
    }

    @Test
    void retryingDebitUnknownReusesTheSameLedgerReference() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord unknown =
                record(withdrawalId, "DEBIT_UNKNOWN", "withdraw-retry");
        when(repository.find(withdrawalId)).thenReturn(unknown);
        when(states.markDebited(eq(withdrawalId), any()))
                .thenReturn(record(withdrawalId, "DEBITED", "withdraw-retry"));
        when(walletClient.createWithdrawal(
                        eq(42L), any(), eq("custody-wallet-withdrawal:withdraw-retry")))
                .thenReturn(
                        Map.of(
                                "id",
                                "wallet-withdrawal-1",
                                "externalReference",
                                "custody-wallet-withdrawal:withdraw-retry",
                                "chain",
                                "ETH",
                                "assetSymbol",
                                "USDT",
                                "toAddress",
                                "0xrecipient",
                                "amount",
                                "25",
                                "fundingSource",
                                "TENANT_POOL",
                                "subject",
                                "user:42"));
        when(states.markSubmitted(eq(withdrawalId), any(), eq("wallet-withdrawal-1")))
                .thenReturn(record(withdrawalId, "SUBMITTED", "withdraw-retry"));

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        when(states.recordAdminRetry(eq(withdrawalId), eq(7L), eq("admin"), eq("manual retry")))
                .thenReturn(unknown);
        CustodyWithdrawalService.WithdrawalResponse response =
                service.retry(withdrawalId, 7L, "admin", "manual retry");

        assertThat(response.status()).isEqualTo("SUBMITTED");
        verify(spotAccountClient)
                .adjustBalance(
                        Mockito.argThat(req ->
                                req != null
                                        && req.amountUnits() == -25_000_000L
                                        && req.asset().equals("USDT")),
                        any(),
                        any());
        verify(walletClient)
                .createWithdrawal(eq(42L), any(), eq("custody-wallet-withdrawal:withdraw-retry"));
    }

    @Test
    void failedCustodyWebhookWaitsForCustodyTerminalStateBeforeRefunding() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord record =
                record(withdrawalId, "SUBMITTED", "withdraw-failed");
        when(states.findByWalletReference(
                        "wallet-withdrawal-1", "custody-wallet-withdrawal:withdraw-failed"))
                .thenReturn(record);
        CustodyWithdrawalModels.WithdrawalRecord pending =
                record(withdrawalId, "FAILED_PENDING", "withdraw-failed");
        when(states.markFailurePending(eq(withdrawalId), any(), any(), eq("wallet-withdrawal-1")))
                .thenReturn(pending);
        when(repository.claimRecoverable(any(), any(), eq(50)))
                .thenReturn(java.util.List.of(pending));
        when(repository.find(withdrawalId)).thenReturn(pending);
        when(walletClient.withdrawalsByExternalReference(
                        eq("custody-wallet-withdrawal:withdraw-failed"),
                        eq("ETH"),
                        eq("USDT"),
                        eq(2)))
                .thenReturn(
                        java.util.List.of(
                                Map.of(
                                        "id",
                                        "wallet-withdrawal-1",
                                        "externalReference",
                                        "custody-wallet-withdrawal:withdraw-failed",
                                        "status",
                                        "FAILED",
                                        "asset",
                                        "USDT",
                                        "chain",
                                        "ETH",
                                        "amount",
                                        "25",
                                        "toAddress",
                                        "0xrecipient",
                                        "subject",
                                        "user:42",
                                        "refundable",
                                        true,
                                        "fundingSource",
                                        "TENANT_POOL")));
        when(states.markRefundPending(eq(withdrawalId), any(), any()))
                .thenReturn(record(withdrawalId, "REFUND_PENDING", "withdraw-failed"));
        when(states.markRefunded(eq(withdrawalId), any(), eq("custody wallet withdrawal failed")))
                .thenReturn(record(withdrawalId, "REFUNDED", "withdraw-failed"));

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        service.handleWebhook(
                "WITHDRAWAL.FAILED",
                Map.of(
                        "data",
                        Map.of(
                                "withdrawalId",
                                "wallet-withdrawal-1",
                                "externalReference",
                                "custody-wallet-withdrawal:withdraw-failed",
                                "asset",
                                "USDT",
                                "chain",
                                "ETH",
                                "amount",
                                "25",
                                "toAddress",
                                "0xrecipient",
                                "subject",
                                "user:42",
                                "refundable",
                                true,
                                "fundingSource",
                                "TENANT_POOL")));

        verify(spotAccountClient, never())
                .adjustBalance(
                        Mockito.argThat(req ->
                                req != null
                                        && req.userId() == 42L
                                        && "USDT".equals(req.asset())
                                        && req.amountUnits() == 25_000_000L
                                        && "custody-wallet-withdrawal:withdraw-failed:refund"
                                                .equals(req.referenceId())),
                        any(),
                        any());
        service.reconcileFailedWithdrawals();

        verify(spotAccountClient)
                .adjustBalance(
                        Mockito.argThat(req ->
                                req != null
                                        && req.amountUnits() == 25_000_000L
                                        && req.asset().equals("USDT")),
                        any(),
                        any());
        verify(states)
                .markRefunded(eq(withdrawalId), any(), eq("custody wallet withdrawal failed"));
    }

    @Test
    void lateFailureAfterConfirmationDoesNotCreditSpotBalanceAgain() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord completed =
                record(withdrawalId, "COMPLETED", "withdraw-late");
        when(states.findByWalletReference(
                        "wallet-withdrawal-1", "custody-wallet-withdrawal:withdraw-late"))
                .thenReturn(completed);

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        assertThatThrownBy(() ->
                        service.handleWebhook(
                                "WITHDRAWAL.FAILED",
                                Map.of(
                                        "data",
                                        Map.of(
                                                "withdrawalId",
                                                "wallet-withdrawal-1",
                                                "externalReference",
                                                "custody-wallet-withdrawal:withdraw-late",
                                                "asset",
                                                "USDT",
                                                "chain",
                                                "ETH",
                                                "amount",
                                                "25",
                                                "toAddress",
                                                "0xrecipient",
                                                "subject",
                                                "user:42",
                                                "refundable",
                                                true,
                                                "fundingSource",
                                                "TENANT_POOL"))))
                .isInstanceOf(IllegalStateException.class);

        verify(spotAccountClient, never())
                .adjustBalance(any(BalanceAdjustmentRequest.class), any(), any());
        verify(states, never()).markRefundPending(any(), any());
    }

    @Test
    void broadcastUnknownWebhookDoesNotSilentlyAcceptFailurePendingState() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord pending =
                record(withdrawalId, "FAILED_PENDING", "withdraw-webhook-conflict");
        when(states.findByWalletReference(
                        "wallet-webhook-conflict",
                        "custody-wallet-withdrawal:withdraw-webhook-conflict"))
                .thenReturn(pending);
        when(states.recordLateBroadcastUnknownObservation(
                        eq(withdrawalId), eq("wallet-webhook-conflict"), any(), any(), eq(null)))
                .thenReturn(false);
        when(states.markBroadcastUnknown(
                        eq(withdrawalId), any(), any(), eq("wallet-webhook-conflict")))
                .thenThrow(new IllegalStateException("invalid webhook source status"));

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        assertThatThrownBy(() ->
                        service.handleWebhook(
                                "WITHDRAWAL.BROADCAST_UNKNOWN",
                                Map.of(
                                        "data",
                                        Map.of(
                                                "withdrawalId",
                                                "wallet-webhook-conflict",
                                                "externalReference",
                                                "custody-wallet-withdrawal:withdraw-webhook-conflict",
                                                "asset",
                                                "USDT",
                                                "chain",
                                                "ETH",
                                                "amount",
                                                "25",
                                                "toAddress",
                                                "0xrecipient",
                                                "subject",
                                                "user:42",
                                                "refundable",
                                                true,
                                                "fundingSource",
                                                "TENANT_POOL"))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void lateBroadcastUnknownWebhookKeepsProviderEventIdOnWithdrawalAudit() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord submitted =
                record(withdrawalId, "SUBMITTED", "withdraw-webhook-late");
        when(states.findByWalletReference(
                        "wallet-webhook-late",
                        "custody-wallet-withdrawal:withdraw-webhook-late",
                        "provider-event-late"))
                .thenReturn(submitted);
        when(states.recordLateBroadcastUnknownObservation(
                        eq(withdrawalId),
                        eq("wallet-webhook-late"),
                        any(),
                        any(),
                        eq("provider-event-late")))
                .thenReturn(true);

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        service.handleWebhook(
                "provider-event-late",
                "WITHDRAWAL.BROADCAST_UNKNOWN",
                Map.of(
                        "data",
                        Map.of(
                                "withdrawalId",
                                "wallet-webhook-late",
                                "externalReference",
                                "custody-wallet-withdrawal:withdraw-webhook-late",
                                "asset",
                                "USDT",
                                "chain",
                                "ETH",
                                "amount",
                                "25",
                                "toAddress",
                                "0xrecipient",
                                "subject",
                                "user:42",
                                "refundable",
                                true,
                                "fundingSource",
                                "TENANT_POOL")));

        verify(states)
                .recordLateBroadcastUnknownObservation(
                        eq(withdrawalId),
                        eq("wallet-webhook-late"),
                        any(),
                        eq("late broadcast-unknown webhook ignored after local status advanced"),
                        eq("provider-event-late"));
    }

    @Test
    void confirmationWinsAfterFailureIsHeldForAuthoritativeReconciliation() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        UUID withdrawalId = UUID.randomUUID();
        CustodyWithdrawalModels.WithdrawalRecord pending =
                record(withdrawalId, "FAILED_PENDING", "withdraw-ordering");
        when(states.findByWalletReference(
                        "wallet-withdrawal-1", "custody-wallet-withdrawal:withdraw-ordering"))
                .thenReturn(pending);
        when(states.markCompleted(eq(withdrawalId), any(), eq("wallet-withdrawal-1")))
                .thenReturn(record(withdrawalId, "COMPLETED", "withdraw-ordering"));

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        service.handleWebhook(
                "WITHDRAWAL.CONFIRMED",
                Map.of(
                        "data",
                        Map.of(
                                "withdrawalId",
                                "wallet-withdrawal-1",
                                "externalReference",
                                "custody-wallet-withdrawal:withdraw-ordering",
                                "asset",
                                "USDT",
                                "chain",
                                "ETH",
                                "amount",
                                "25",
                                "toAddress",
                                "0xrecipient",
                                "subject",
                                "user:42",
                                "refundable",
                                true,
                                "fundingSource",
                                "TENANT_POOL")));

        verify(states).markCompleted(eq(withdrawalId), any(), eq("wallet-withdrawal-1"));
        verify(spotAccountClient, never())
                .adjustBalance(any(BalanceAdjustmentRequest.class), any(), any());
        verify(states, never()).markRefundPending(any(), any());
    }

    @Test
    void localHistoryRemainsAvailableWhenCustodyHistoryIsUnavailable() {
        GatewayProperties properties = new GatewayProperties();
        CustodyWithdrawalRepository repository = Mockito.mock(CustodyWithdrawalRepository.class);
        CustodyWithdrawalStateService states = Mockito.mock(CustodyWithdrawalStateService.class);
        CustodyWalletClient walletClient = Mockito.mock(CustodyWalletClient.class);
        AccountCommandGateway spotAccountClient = Mockito.mock(AccountCommandGateway.class);
        WithdrawalValuationClient valuationClient = Mockito.mock(WithdrawalValuationClient.class);
        when(walletClient.withdrawals(42L, "ETH", "USDT", 50))
                .thenThrow(new IllegalStateException("custody history unavailable"));
        when(repository.listForUser(42L, "ETH", "USDT", 50))
                .thenReturn(
                        java.util.List.of(
                                record(
                                        UUID.randomUUID(),
                                        "BROADCAST_UNKNOWN",
                                        "withdraw-history")));

        CustodyWithdrawalService service =
                service(
                        properties,
                        repository,
                        states,
                        walletClient,
                        spotAccountClient,
                        valuationClient);

        assertThat(service.history(42L, "ETH", "USDT", 50))
                .singleElement()
                .satisfies(row -> {
                    assertThat(row)
                            .containsEntry("status", "BROADCAST_UNKNOWN")
                            .containsEntry("custodyWalletUnavailable", true);
                });
    }

    private CustodyWithdrawalService service(
            GatewayProperties properties,
            CustodyWithdrawalRepository repository,
            CustodyWithdrawalStateService states,
            CustodyWalletClient walletClient,
            AccountCommandGateway accountCommands,
            WithdrawalValuationClient valuationClient) {
        GatewayProductServices products = Mockito.mock(GatewayProductServices.class);
        Mockito.when(products.service(ProductLine.SPOT, AccountCommandGateway.class))
                .thenReturn(accountCommands);
        CustodyWithdrawalRefundService refundService =
                new CustodyWithdrawalRefundService(states, products, new ObjectMapper());
        CustodyWithdrawalReconciliationService reconciliationService =
                new CustodyWithdrawalReconciliationService(
                        repository, states, walletClient, refundService, new ObjectMapper());

        return new CustodyWithdrawalService(
                properties,
                repository,
                states,
                walletClient,
                products,
                valuationClient,
                refundService,
                reconciliationService,
                new ObjectMapper(),
                assets);
    }

    private CustodyWithdrawalService.WithdrawalRequest request() {
        return new CustodyWithdrawalService.WithdrawalRequest(
                null, "ETH", "USDT", "0xrecipient", "25", null, 0L);
    }

    private CustodyWithdrawalModels.WithdrawalRecord record(UUID id, String status) {
        return record(id, status, "withdraw-unknown");
    }

    private CustodyWithdrawalModels.WithdrawalRecord record(UUID id, String status, String key) {
        return new CustodyWithdrawalModels.WithdrawalRecord(
                id,
                42L,
                key,
                "hash",
                "ETH",
                "USDT",
                null,
                "0xrecipient",
                "25",
                25_000_000L,
                new BigDecimal("25"),
                "custody-wallet-withdrawal:" + key,
                "custody-wallet-withdrawal:" + key,
                "{}",
                status,
                null,
                null,
                null,
                null,
                Instant.now(),
                Instant.now(),
                null,
                null,
                null,
                null,
                null,
                new com.surprising.gateway.provider.model.CustodyWithdrawalModels.FeeSnapshot(
                        "0", 0L, "25", 25_000_000L, 1, 0L),
                "TENANT_POOL");
    }
}
