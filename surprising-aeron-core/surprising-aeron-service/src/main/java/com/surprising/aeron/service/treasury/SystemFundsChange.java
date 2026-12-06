package com.surprising.aeron.service.treasury;

import com.surprising.aeron.protocol.CoreGuards;

/** 所属命令或 Lane 的系统资金差额，按资产归集费用、保险、亏空、资金费残差、舍入及清算。 */
public final class SystemFundsChange {
    public static final int SINGLE_COMMAND_CAPACITY = 4;
    private final int capacity;
    private int firstAssetId;
    private long firstFeeUnits;
    private long firstInsuranceUnits;
    private long firstDeficitUnits;
    private long firstFundingResidualUnits;
    private long firstRoundingResidualUnits;
    private long firstClearingUnits;
    private int[] assetIds;
    private long[] feeUnits;
    private long[] insuranceUnits;
    private long[] deficitUnits;
    private long[] fundingResidualUnits;
    private long[] roundingResidualUnits;
    private long[] clearingUnits;
    private int size;

    public SystemFundsChange() {
        this(SINGLE_COMMAND_CAPACITY);
    }

    public SystemFundsChange(int capacity) {
        CoreGuards.rejectIf(capacity <= 0, "treasury delta capacity must be positive");
        this.capacity = capacity;
    }

    public void addFee(int assetId, long units) {
        int index = entry(assetId);
        if (feeUnits == null) firstFeeUnits = Math.addExact(firstFeeUnits, units);
        else feeUnits[index] = Math.addExact(feeUnits[index], units);
    }

    public void addInsurance(int assetId, long units) {
        int index = entry(assetId);
        if (insuranceUnits == null) firstInsuranceUnits = Math.addExact(firstInsuranceUnits, units);
        else insuranceUnits[index] = Math.addExact(insuranceUnits[index], units);
    }

    public void addDeficit(int assetId, long units) {
        int index = entry(assetId);
        if (deficitUnits == null) firstDeficitUnits = Math.addExact(firstDeficitUnits, units);
        else deficitUnits[index] = Math.addExact(deficitUnits[index], units);
    }

    public void addFundingResidual(int assetId, long units) {
        int index = entry(assetId);
        if (fundingResidualUnits == null) {
            firstFundingResidualUnits = Math.addExact(firstFundingResidualUnits, units);
        } else fundingResidualUnits[index] = Math.addExact(fundingResidualUnits[index], units);
    }

    public void addRoundingResidual(int assetId, long units) {
        int index = entry(assetId);
        if (roundingResidualUnits == null) {
            firstRoundingResidualUnits = Math.addExact(firstRoundingResidualUnits, units);
        } else roundingResidualUnits[index] = Math.addExact(roundingResidualUnits[index], units);
    }

    public void addClearing(int assetId, long units) {
        int index = entry(assetId);
        if (clearingUnits == null) firstClearingUnits = Math.addExact(firstClearingUnits, units);
        else clearingUnits[index] = Math.addExact(clearingUnits[index], units);
    }

    public void merge(SystemFundsChange other) {
        CoreGuards.rejectIf(other == null, "treasury delta is required");
        for (int index = 0; index < other.size; index++) {
            int assetId = (other.assetIds == null ? other.firstAssetId : other.assetIds[index]);
            addFee(assetId, (other.feeUnits == null ? other.firstFeeUnits : other.feeUnits[index]));
            addInsurance(
                    assetId,
                    (other.insuranceUnits == null
                            ? other.firstInsuranceUnits
                            : other.insuranceUnits[index]));
            addDeficit(
                    assetId,
                    (other.deficitUnits == null
                            ? other.firstDeficitUnits
                            : other.deficitUnits[index]));
            addFundingResidual(
                    assetId,
                    (other.fundingResidualUnits == null
                            ? other.firstFundingResidualUnits
                            : other.fundingResidualUnits[index]));
            addRoundingResidual(
                    assetId,
                    (other.roundingResidualUnits == null
                            ? other.firstRoundingResidualUnits
                            : other.roundingResidualUnits[index]));
            addClearing(
                    assetId,
                    (other.clearingUnits == null
                            ? other.firstClearingUnits
                            : other.clearingUnits[index]));
        }
    }

    public void apply(SystemFunds systemFunds) {
        CoreGuards.rejectIf(systemFunds == null, "treasury is required");
        // 普通结算通常只有一个资产，先算好全部新值，再调用 setter，避免为加法预检重复读取。
        if (size == 1) {
            int assetId = (assetIds == null ? firstAssetId : assetIds[0]);
            long fee =
                    Math.addExact(
                            systemFunds.fee(assetId),
                            (feeUnits == null ? firstFeeUnits : feeUnits[0]));
            long insurance =
                    Math.addExact(
                            systemFunds.insurance(assetId),
                            (insuranceUnits == null ? firstInsuranceUnits : insuranceUnits[0]));
            long deficit =
                    Math.addExact(
                            systemFunds.insuranceDeficit(assetId),
                            (deficitUnits == null ? firstDeficitUnits : deficitUnits[0]));
            long fundingResidual =
                    Math.addExact(
                            systemFunds.fundingResidual(assetId),
                            (fundingResidualUnits == null
                                    ? firstFundingResidualUnits
                                    : fundingResidualUnits[0]));
            long roundingResidual =
                    Math.addExact(
                            systemFunds.roundingResidual(assetId),
                            (roundingResidualUnits == null
                                    ? firstRoundingResidualUnits
                                    : roundingResidualUnits[0]));
            long clearing =
                    Math.addExact(
                            systemFunds.clearingPnl(assetId),
                            (clearingUnits == null ? firstClearingUnits : clearingUnits[0]));
            systemFunds.setFee(assetId, fee);
            systemFunds.setInsurance(assetId, insurance, deficit);
            systemFunds.setFundingResidual(assetId, fundingResidual);
            systemFunds.setRoundingResidual(assetId, roundingResidual);
            systemFunds.setClearingPnl(assetId, clearing);
            return;
        }
        for (int index = 0; index < size; index++) {
            int assetId = assetIds[index];
            Math.addExact(systemFunds.fee(assetId), feeUnits[index]);
            Math.addExact(systemFunds.insurance(assetId), insuranceUnits[index]);
            Math.addExact(systemFunds.insuranceDeficit(assetId), deficitUnits[index]);
            Math.addExact(systemFunds.fundingResidual(assetId), fundingResidualUnits[index]);
            Math.addExact(systemFunds.roundingResidual(assetId), roundingResidualUnits[index]);
            Math.addExact(systemFunds.clearingPnl(assetId), clearingUnits[index]);
        }
        for (int index = 0; index < size; index++) {
            int assetId = assetIds[index];
            systemFunds.setFee(assetId, Math.addExact(systemFunds.fee(assetId), feeUnits[index]));
            systemFunds.setInsurance(
                    assetId,
                    Math.addExact(systemFunds.insurance(assetId), insuranceUnits[index]),
                    Math.addExact(systemFunds.insuranceDeficit(assetId), deficitUnits[index]));
            systemFunds.setFundingResidual(
                    assetId,
                    Math.addExact(
                            systemFunds.fundingResidual(assetId), fundingResidualUnits[index]));
            systemFunds.setRoundingResidual(
                    assetId,
                    Math.addExact(
                            systemFunds.roundingResidual(assetId), roundingResidualUnits[index]));
            systemFunds.setClearingPnl(
                    assetId, Math.addExact(systemFunds.clearingPnl(assetId), clearingUnits[index]));
        }
    }

    public void clear() {
        size = 0;
    }

    private int entry(int assetId) {
        CoreGuards.rejectIf(assetId < 0, "assetId must be non-negative");
        int existing = indexOf(assetId);
        if (existing >= 0) return existing;
        CoreGuards.rejectStateIf(
                size == capacity, "account lane treasury contribution capacity exceeded");
        if (size == 0 && assetIds == null) {
            firstAssetId = assetId;
            firstFeeUnits = 0;
            firstInsuranceUnits = 0;
            firstDeficitUnits = 0;
            firstFundingResidualUnits = 0;
            firstRoundingResidualUnits = 0;
            firstClearingUnits = 0;
        } else {
            ensureArrays();
            assetIds[size] = assetId;
            feeUnits[size] = 0;
            insuranceUnits[size] = 0;
            deficitUnits[size] = 0;
            fundingResidualUnits[size] = 0;
            roundingResidualUnits[size] = 0;
            clearingUnits[size] = 0;
        }
        return size++;
    }

    private int indexOf(int assetId) {
        for (int index = 0; index < size; index++)
            if ((assetIds == null ? firstAssetId : assetIds[index]) == assetId) return index;
        return -1;
    }

    private void ensureArrays() {
        if (assetIds != null) return;
        assetIds = new int[capacity];
        feeUnits = new long[capacity];
        insuranceUnits = new long[capacity];
        deficitUnits = new long[capacity];
        fundingResidualUnits = new long[capacity];
        roundingResidualUnits = new long[capacity];
        clearingUnits = new long[capacity];
        if (size != 0) {
            assetIds[0] = firstAssetId;
            feeUnits[0] = firstFeeUnits;
            insuranceUnits[0] = firstInsuranceUnits;
            deficitUnits[0] = firstDeficitUnits;
            fundingResidualUnits[0] = firstFundingResidualUnits;
            roundingResidualUnits[0] = firstRoundingResidualUnits;
            clearingUnits[0] = firstClearingUnits;
        }
    }
}
