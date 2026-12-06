package com.surprising.insurance.api.model;

import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;

public final class InsuranceModels {
    private InsuranceModels() {}

    public record InsuranceCoverageQueryResponse(
            int count,
            List<InsuranceCoverageResponse> coverages,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record InsuranceCoverageResponse(
            long coverageId,
            long userId,
            String asset,
            long requestedUnits,
            long coveredUnits,
            long remainingDeficitUnits,
            String status,
            String reason,
            Instant createdAt,
            Instant updatedAt) {}

    public record InsuranceFundAdjustmentRequest(
            @NotBlank @Size(max = 20) String asset,
            long amountUnits,
            @NotBlank @Size(max = 128) String referenceId,
            @Size(max = 256) String reason) {}

    public record InsuranceFundBalanceQueryResponse(
            int count, List<InsuranceFundBalanceResponse> balances) {}

    public record InsuranceFundBalanceResponse(
            String asset, long balanceUnits, Instant updatedAt) {}

    public record InsuranceFundLedgerResponse(
            long entryId,
            String asset,
            long amountUnits,
            long balanceAfterUnits,
            String referenceType,
            String referenceId,
            String reason,
            Instant createdAt) {}

    public record InsuranceLedgerQueryResponse(
            int count,
            List<InsuranceFundLedgerResponse> entries,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}
}
