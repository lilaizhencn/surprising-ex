package com.surprising.account.provider.service;

import com.surprising.account.api.model.AccountApiModels.*;
import com.surprising.account.api.model.GatewayAccountModels.*;
import com.surprising.account.provider.config.AccountProperties;
import com.surprising.account.provider.exception.AccountStateUnavailableException;
import com.surprising.account.provider.repository.BalanceAdjustmentRepository;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class AccountCommandGateway {
    private final AccountProperties properties;
    private final AccountAeronGateway aeron;
    private final BalanceAdjustmentRepository adjustments;

    public AccountCommandGateway(
            AccountProperties properties,
            AccountAeronGateway aeron,
            BalanceAdjustmentRepository adjustments) {
        this.properties = properties;
        this.aeron = aeron;
        this.adjustments = adjustments;
    }

    public BalanceResponse adjustBalance(
            BalanceAdjustmentRequest request, String adminUserId, String adminUsername) {
        return executeAdjustment(
                "balance-adjust",
                "BASIC",
                request.userId(),
                request.asset(),
                request.amountUnits(),
                request.referenceId(),
                request.reason(),
                adminUserId,
                adminUsername);
    }

    public ProductBalanceResponse adjustProductBalance(
            ProductBalanceAdjustmentRequest request, String adminUserId, String adminUsername) {
        requireProductAccount(request.accountType(), "产品余额调整");
        BalanceResponse balance =
                executeAdjustment(
                        "product-balance-adjust",
                        "PRODUCT",
                        request.userId(),
                        request.asset(),
                        request.amountUnits(),
                        request.referenceId(),
                        request.reason(),
                        adminUserId,
                        adminUsername);
        return new ProductBalanceResponse(
                request.userId(),
                request.accountType(),
                balance.asset(),
                balance.availableUnits(),
                balance.lockedUnits(),
                balance.equityUnits(),
                balance.updatedAt());
    }

    private BalanceResponse executeAdjustment(
            String operation,
            String scope,
            long userId,
            String rawAsset,
            long amountUnits,
            String referenceId,
            String reason,
            String adminUserId,
            String adminUsername) {
        UUID commandId = commandId(operation, userId, referenceId);
        String asset = adjustmentAsset(rawAsset);
        adjustments.prepare(
                properties.getProductLine(),
                commandId,
                scope,
                adminId(adminUserId),
                adminUsername,
                userId,
                asset,
                amountUnits,
                referenceId.trim(),
                reason);
        aeron.command(
                CoreMessageType.ADJUST_BALANCE,
                commandId,
                userId,
                TradingCommandCodec.encodeBalanceAdjustment(
                        new BalanceAdjustmentCommand(asset, amountUnits)));
        return balance(requireUserState(userId), rawAsset);
    }

    public ProductTransferResponse transfer(ProductTransferRequest request) {
        throw new IllegalStateException("跨产品线划转必须经 surprising-gateway 编排");
    }

    public ProductBalanceResponse transferOut(ProductTransferOperationRequest request) {
        requireProductLine(request.sourceProductLine(), "划转扣款");
        aeron.command(
                CoreMessageType.TRANSFER_OUT,
                transferCommandId("out", request),
                request.userId(),
                TradingCommandCodec.encodeTransferFunds(command(request)));
        return productBalance(request.userId(), request.sourceAccountType(), request.asset());
    }

    public ProductBalanceResponse transferIn(ProductTransferOperationRequest request) {
        requireProductLine(request.targetProductLine(), "划转入账");
        aeron.command(
                CoreMessageType.TRANSFER_IN,
                transferCommandId("in", request),
                request.recipientUserId(),
                TradingCommandCodec.encodeTransferFunds(command(request)));
        return productBalance(
                request.recipientUserId(), request.targetAccountType(), request.asset());
    }

    public void completeTransfer(ProductTransferOperationRequest request) {
        requireProductLine(request.sourceProductLine(), "划转完成");
        aeron.command(
                CoreMessageType.COMPLETE_TRANSFER,
                transferCommandId("complete", request),
                request.userId(),
                TradingCommandCodec.encodeCompleteTransfer(
                        new CompleteTransferCommand(request.transferId())));
    }

    public java.util.List<ProductTransferOperationRequest> pendingTransfers(int limit) {
        CoreResponse response =
                aeron.query(
                        CoreMessageType.PENDING_TRANSFER_QUERY,
                        UUID.randomUUID(),
                        CorePendingTransferCodec.encodeQuery(limit));
        if (response.status()
                != com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus.OK) {
            throw new AccountStateUnavailableException(
                    "Aeron pending transfer query failed: " + response.resultCode());
        }
        return CorePendingTransferCodec.decode(response.data()).stream()
                .map(value ->
                        new ProductTransferOperationRequest(
                                value.transferId(),
                                value.sourceUserId(),
                                value.sourceProductLine(),
                                value.targetProductLine(),
                                AccountType.valueOf(value.sourceAccountType()),
                                AccountType.valueOf(value.targetAccountType()),
                                value.asset(),
                                value.amountUnits(),
                                value.referenceId(),
                                value.reason(),
                                value.targetUserId()))
                .toList();
    }

    public PositionModeResponse updatePositionMode(PositionModeUpdateRequest request) {
        UUID commandId = commandId("position-mode", request.userId(), request.referenceId());
        aeron.command(
                CoreMessageType.UPDATE_POSITION_MODE,
                commandId,
                request.userId(),
                TradingCommandCodec.encodeUpdatePositionMode(
                        new UpdatePositionModeCommand(
                                CorePositionMode.valueOf(request.positionMode().name()))));
        CoreUserStateView state = requireUserState(request.userId());
        return new PositionModeResponse(
                state.productLine(),
                state.userId(),
                PositionMode.valueOf(state.positionMode().name()),
                Instant.now());
    }

    public PositionMarginAdjustmentResponse adjustPositionMargin(
            PositionMarginAdjustmentRequest request) {
        if (request.marginMode() != MarginMode.ISOLATED) {
            throw new com.surprising.account.provider.exception.AccountCommandRejectedException(
                    "POSITION_MARGIN_ADJUSTMENT_INVALID",
                    "Aeron command rejected: POSITION_MARGIN_ADJUSTMENT_INVALID");
        }
        UUID commandId = commandId("position-margin", request.userId(), request.referenceId());
        aeron.command(
                CoreMessageType.ADJUST_POSITION_MARGIN,
                commandId,
                request.userId(),
                TradingCommandCodec.encodeAdjustPositionMargin(
                        new AdjustPositionMarginCommand(
                                request.instrumentId(),
                                CorePositionSide.valueOf(request.positionSide().name()),
                                request.amountUnits())));
        CoreUserStateView state = requireUserState(request.userId());
        var position =
                state.positions().stream()
                        .filter(value ->
                                value.instrumentId().equalsIgnoreCase(request.instrumentId()))
                        .filter(value ->
                                value.marginMode().name().equals(request.marginMode().name()))
                        .filter(value ->
                                value.positionSide().name().equals(request.positionSide().name()))
                        .findFirst()
                        .orElseThrow(() ->
                                new AccountStateUnavailableException("Aeron position missing"));
        BalanceResponse balance = balance(state, position.marginAsset());
        return new PositionMarginAdjustmentResponse(
                request.userId(),
                position.instrumentId(),
                position.marginAsset(),
                MarginMode.valueOf(position.marginMode().name()),
                PositionSide.valueOf(position.positionSide().name()),
                request.amountUnits(),
                position.positionMarginUnits(),
                balance.availableUnits(),
                balance.lockedUnits(),
                balance.equityUnits(),
                request.referenceId(),
                Instant.now());
    }

    private CoreUserStateView requireUserState(long userId) {
        CoreUserStateView state = aeron.userState(userId);
        if (state == null)
            throw new AccountStateUnavailableException("Aeron user state missing: " + userId);
        return state;
    }

    private static BalanceResponse balance(CoreUserStateView state, String asset) {
        String normalized = asset.trim().toUpperCase(java.util.Locale.ROOT);
        return state.balances().stream()
                .filter(value -> value.asset().equals(normalized))
                .findFirst()
                .map(value ->
                        new BalanceResponse(
                                state.userId(),
                                value.asset(),
                                value.availableUnits(),
                                value.lockedUnits(),
                                Math.addExact(value.availableUnits(), value.lockedUnits()),
                                Instant.now()))
                .orElseGet(() ->
                        new BalanceResponse(state.userId(), normalized, 0, 0, 0, Instant.now()));
    }

    private ProductBalanceResponse productBalance(
            long userId, AccountType accountType, String asset) {
        BalanceResponse balance = balance(requireUserState(userId), asset);
        return new ProductBalanceResponse(
                userId,
                accountType,
                balance.asset(),
                balance.availableUnits(),
                balance.lockedUnits(),
                balance.equityUnits(),
                balance.updatedAt());
    }

    private TransferFundsCommand command(ProductTransferOperationRequest request) {
        return new TransferFundsCommand(
                request.transferId(),
                request.sourceProductLine(),
                request.targetProductLine(),
                request.sourceAccountType().name(),
                request.targetAccountType().name(),
                request.asset(),
                request.amountUnits(),
                request.referenceId(),
                request.reason(),
                request.userId(),
                request.recipientUserId());
    }

    private UUID transferCommandId(String phase, ProductTransferOperationRequest request) {
        return commandId(
                "transfer-" + phase, request.userId(), Long.toString(request.transferId()));
    }

    private static String adjustmentAsset(String asset) {
        Guards.requireNonBlank(asset, "asset is required");
        return asset.trim().toUpperCase(java.util.Locale.ROOT);
    }

    private static Long adminId(String value) {
        if (value == null) return null;
        long id = Long.parseLong(value.trim());
        Guards.rejectIf(id <= 0, "admin userId must be positive");
        return id;
    }

    private UUID commandId(String operation, long userId, String referenceId) {
        Guards.requireNonBlank(referenceId, "referenceId is required");
        String identity =
                properties.getProductLine()
                        + ":"
                        + userId
                        + ":"
                        + operation
                        + ":"
                        + referenceId.trim();
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }

    private void requireProductAccount(AccountType accountType, String operation) {
        ProductLine current = properties.getProductLine();
        Guards.rejectStateIf(
                accountType == null || accountType.productLine().orElse(null) != current,
                () -> operation + "的账户类型与当前产品线不匹配: " + current);
    }

    private void requireProductLine(ProductLine productLine, String operation) {
        ProductLine current = properties.getProductLine();
        Guards.rejectStateIf(
                productLine != current, () -> operation + "的产品线与当前 Core 不匹配: " + current);
    }
}
