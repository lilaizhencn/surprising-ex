package com.surprising.account.api.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.surprising.account.api.model.AccountApiModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;

public final class GatewayAccountModels {
    private GatewayAccountModels() {}

    public record AccountLedgerEntryResponse(
            long entryId,
            long userId,
            String asset,
            long amountUnits,
            long balanceAfterUnits,
            String referenceType,
            String referenceId,
            String reason,
            Long tradeId,
            Long orderId,
            String instrumentId,
            Long feeRatePpm,
            Instant createdAt) {}

    public record AccountLedgerQueryResponse(
            int count,
            List<AccountLedgerEntryResponse> entries,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record AdminBalanceAdjustmentQueryResponse(
            int count,
            List<AdminBalanceAdjustmentRecord> adjustments,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record AdminBalanceAdjustmentRecord(
            long adjustmentId,
            String adjustmentKind,
            long adminUserId,
            String adminUsername,
            long userId,
            AccountType accountType,
            String asset,
            long amountUnits,
            long balanceAfterUnits,
            String referenceId,
            String reason,
            Instant createdAt) {}

    public record BalanceAdjustmentRequest(
            @Positive long userId,
            @NotBlank @Size(max = 20) String asset,
            long amountUnits,
            @NotBlank @Size(max = 128) String referenceId,
            @Size(max = 128) String reason) {}

    /**
     * 一个未平仓量分片的不可变快照。
     *
     * <p>账户模块只发布分片的绝对值，消费方可以按修订号幂等替换，避免重复消费增量造成重复累加。
     */
    public record OpenInterestShardSnapshot(
            ProductLine productLine,
            String instrumentId,
            int shardId,
            long longQuantitySteps,
            long shortQuantitySteps,
            long revision,
            Instant updatedAt) {
        public OpenInterestShardSnapshot {
            Guards.requireNonNull(productLine, "productLine is required");
            Guards.requireNonBlank(instrumentId, "instrumentId is required");
            instrumentId = instrumentId.trim().toUpperCase();
            Guards.rejectIf(shardId < 0 || shardId >= 64, "shardId must be in [0, 63]");
            Guards.rejectIf(
                    longQuantitySteps < 0L || shortQuantitySteps < 0L,
                    "open interest quantities must not be negative");
            Guards.rejectIf(
                    revision <= 0L || updatedAt == null, "revision and updatedAt are required");
        }
    }

    /** 账户模块提供给其他服务启动恢复使用的未平仓量完整快照。 */
    public record OpenInterestSnapshotResponse(
            ProductLine productLine,
            long snapshotRevision,
            Instant snapshotAt,
            List<OpenInterestShardSnapshot> shards) {
        public OpenInterestSnapshotResponse {
            Guards.requireNonNull(productLine, "productLine is required");
            Guards.rejectIf(
                    snapshotRevision < 0L || snapshotAt == null,
                    "snapshot revision and time are required");
            shards = shards == null ? List.of() : List.copyOf(shards);
            shards.forEach(shard -> {
                Guards.rejectIf(
                        shard.productLine() != productLine, "snapshot shard product line mismatch");
            });
        }
    }

    public record ProductBalanceAdjustmentRequest(
            @Positive long userId,
            @NotNull AccountType accountType,
            @NotBlank @Size(max = 20) String asset,
            long amountUnits,
            @NotBlank @Size(max = 128) String referenceId,
            @Size(max = 128) String reason) {}

    public record ProductLedgerEntryResponse(
            @JsonFormat(shape = JsonFormat.Shape.STRING) long entryId,
            @JsonFormat(shape = JsonFormat.Shape.STRING) long userId,
            AccountType accountType,
            String asset,
            @JsonFormat(shape = JsonFormat.Shape.STRING) long amountUnits,
            @JsonFormat(shape = JsonFormat.Shape.STRING) long balanceAfterUnits,
            String referenceType,
            String referenceId,
            String reason,
            String instrumentId,
            Instant createdAt) {}

    public record ProductLedgerQueryResponse(
            int count,
            List<ProductLedgerEntryResponse> entries,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record ProductTransferOperationRequest(
            @Positive long transferId,
            @Positive long userId,
            @NotNull ProductLine sourceProductLine,
            @NotNull ProductLine targetProductLine,
            @NotNull AccountType sourceAccountType,
            @NotNull AccountType targetAccountType,
            @NotBlank @Size(max = 20) String asset,
            @Positive long amountUnits,
            @NotBlank @Size(max = 128) String referenceId,
            @Size(max = 256) String reason,
            @Positive long recipientUserId) {
        /** Same-user product allocation. */
        public ProductTransferOperationRequest(
                long transferId,
                long userId,
                ProductLine sourceProductLine,
                ProductLine targetProductLine,
                AccountType sourceAccountType,
                AccountType targetAccountType,
                String asset,
                long amountUnits,
                String referenceId,
                String reason) {
            this(
                    transferId,
                    userId,
                    sourceProductLine,
                    targetProductLine,
                    sourceAccountType,
                    targetAccountType,
                    asset,
                    amountUnits,
                    referenceId,
                    reason,
                    userId);
        }
    }

    public record ProductTransferRecordQueryResponse(
            int count,
            List<ProductTransferRecordResponse> transfers,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record ProductTransferRecordResponse(
            long transferId,
            long userId,
            AccountType sourceAccountType,
            AccountType targetAccountType,
            String asset,
            long amountUnits,
            String referenceId,
            String status,
            String reason,
            Instant createdAt,
            Instant updatedAt) {}
}
