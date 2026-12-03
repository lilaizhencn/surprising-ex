package com.surprising.account.api.model;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.model.TradingApiModels.PositionMode;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class AccountApiModels {
    private AccountApiModels() {}

    public enum AccountType {
        FUNDING(null),
        SPOT(ProductLine.SPOT),
        USDT_PERPETUAL(ProductLine.LINEAR_PERPETUAL),
        COIN_PERPETUAL(ProductLine.INVERSE_PERPETUAL),
        USDT_DELIVERY(ProductLine.LINEAR_DELIVERY),
        COIN_DELIVERY(ProductLine.INVERSE_DELIVERY),
        OPTION(ProductLine.OPTION);

        private final ProductLine productLine;

        AccountType(ProductLine productLine) {
            this.productLine = productLine;
        }

        public Optional<ProductLine> productLine() {
            return Optional.ofNullable(productLine);
        }
    }

    public record BalanceQueryResponse(
            int count,
            List<BalanceResponse> balances) {
    }

    public record BalanceResponse(
            long userId,
            String asset,
            long availableUnits,
            long lockedUnits,
            long equityUnits,
            Instant updatedAt) {
    }

    public record PositionMarginAdjustmentRequest(
            @Positive long userId,
            @NotBlank @Size(max = 64) String instrumentId,
            MarginMode marginMode,
            PositionSide positionSide,
            long amountUnits,
            @NotBlank @Size(max = 128) String referenceId,
            @Size(max = 128) String reason) {

        public PositionMarginAdjustmentRequest {
            marginMode = MarginMode.defaultIfNull(marginMode);
            positionSide = PositionSide.defaultIfNull(positionSide);
        }

        public PositionMarginAdjustmentRequest(long userId,
                                               String instrumentId,
                                               MarginMode marginMode,
                                               long amountUnits,
                                               String referenceId,
                                               String reason) {
            this(userId, instrumentId, marginMode, PositionSide.NET, amountUnits, referenceId, reason);
        }
    }

    public record PositionMarginAdjustmentResponse(
            long userId,
            String instrumentId,
            String asset,
            MarginMode marginMode,
            PositionSide positionSide,
            long amountUnits,
            long positionMarginUnits,
            long availableUnits,
            long lockedUnits,
            long equityUnits,
            String referenceId,
            Instant updatedAt) {

        public PositionMarginAdjustmentResponse {
            marginMode = MarginMode.defaultIfNull(marginMode);
            positionSide = PositionSide.defaultIfNull(positionSide);
        }

        public PositionMarginAdjustmentResponse(long userId,
                                                String instrumentId,
                                                String asset,
                                                MarginMode marginMode,
                                                long amountUnits,
                                                long positionMarginUnits,
                                                long availableUnits,
                                                long lockedUnits,
                                                long equityUnits,
                                                String referenceId,
                                                Instant updatedAt) {
            this(userId, instrumentId, asset, marginMode, PositionSide.NET, amountUnits, positionMarginUnits, availableUnits,
                    lockedUnits, equityUnits, referenceId, updatedAt);
        }
    }

    public record PositionMarginResponse(
            long userId,
            String instrumentId,
            String asset,
            MarginMode marginMode,
            PositionSide positionSide,
            long marginUnits,
            Instant updatedAt) {

        public PositionMarginResponse {
            marginMode = MarginMode.defaultIfNull(marginMode);
            positionSide = PositionSide.defaultIfNull(positionSide);
        }

        public PositionMarginResponse(long userId,
                                      String instrumentId,
                                      String asset,
                                      MarginMode marginMode,
                                      long marginUnits,
                                      Instant updatedAt) {
            this(userId, instrumentId, asset, marginMode, PositionSide.NET, marginUnits, updatedAt);
        }
    }

    public record PositionModeResponse(
            ProductLine productLine,
            long userId,
            PositionMode positionMode,
            Instant updatedAt) {

        public PositionModeResponse {
            productLine = Objects.requireNonNull(productLine, "productLine");
            positionMode = PositionMode.defaultIfNull(positionMode);
        }
    }

    public record PositionModeUpdateRequest(
            @Positive long userId,
            ProductLine productLine,
            @NotNull PositionMode positionMode,
            @NotBlank @Size(max = 128) String referenceId) {

        public PositionModeUpdateRequest {
            positionMode = PositionMode.defaultIfNull(positionMode);
        }
    }

    public record PositionQueryResponse(
            int count,
            List<PositionResponse> positions) {
    }

    public record PositionResponse(
            long userId,
            String instrumentId,
            MarginMode marginMode,
            PositionSide positionSide,
            long signedQuantitySteps,
            long entryPriceTicks,
            long realizedPnlUnits,
            Instant updatedAt) {

        public PositionResponse {
            marginMode = MarginMode.defaultIfNull(marginMode);
            positionSide = PositionSide.defaultIfNull(positionSide);
        }

        public PositionResponse(long userId,
                                String instrumentId,
                                MarginMode marginMode,
                                long signedQuantitySteps,
                                long entryPriceTicks,
                                long realizedPnlUnits,
                                Instant updatedAt) {
            this(userId, instrumentId, marginMode, PositionSide.NET, signedQuantitySteps, entryPriceTicks,
                    realizedPnlUnits, updatedAt);
        }

        public PositionResponse(long userId,
                                String instrumentId,
                                long signedQuantitySteps,
                                long entryPriceTicks,
                                long realizedPnlUnits,
                                Instant updatedAt) {
            this(userId, instrumentId, MarginMode.CROSS, PositionSide.NET, signedQuantitySteps, entryPriceTicks,
                    realizedPnlUnits, updatedAt);
        }
    }

    public record ProductBalanceQueryResponse(
            int count,
            List<ProductBalanceResponse> balances) {
    }

    public record ProductBalanceResponse(
            long userId,
            AccountType accountType,
            String asset,
            long availableUnits,
            long lockedUnits,
            long equityUnits,
            Instant updatedAt) {
    }

    public record ProductTransferRequest(
            @Positive long userId,
            @NotNull AccountType sourceAccountType,
            @NotNull AccountType targetAccountType,
            @NotBlank @Size(max = 20) String asset,
            @Positive long amountUnits,
            @NotBlank @Size(max = 128) String referenceId,
            @Size(max = 128) String reason) {
    }

    public record ProductTransferResponse(
            long transferId,
            long userId,
            AccountType sourceAccountType,
            AccountType targetAccountType,
            String asset,
            long amountUnits,
            String referenceId,
            String status,
            ProductBalanceResponse sourceBalance,
            ProductBalanceResponse targetBalance,
            Instant createdAt) {
    }
}
