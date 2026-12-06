package com.surprising.aeron.service.funding;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.product.ProductTradingRules;
import com.surprising.aeron.service.treasury.*;
import com.surprising.aeron.support.collection.ImmutableLongArrayList;
import com.surprising.instrument.api.math.PerpetualContractMath;
import java.util.ArrayList;
import java.util.List;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.eclipse.collections.impl.list.mutable.primitive.LongArrayList;

/** 永续合约资金费的账户与财库处理。账本记录实际收付的反向差额与分页进度，Owner 最后推进修订号。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class FundingSettlementService {
    public static FundingWork prepare(
            FundingWork reuse,
            ApplyFundingCommand command,
            Iterable<Long> indexedUserIds,
            AccountBook accountBook,
            IdIndex identities) {
        CoreGuards.rejectIf(
                command == null
                        || indexedUserIds == null
                        || accountBook == null
                        || identities == null,
                "invalid perpetual funding apply");
        accountBook.assertOwner();
        if (!accountBook.productLine().isFundingProduct())
            throw new CoreStateRejectedException(
                    "PRODUCT_LINE_UNSUPPORTED", "funding requires perpetual product");
        CoreInstrument instrument = accountBook.instrument(command.instrumentId());
        if (instrument == null) {
            throw new CoreStateRejectedException(
                    "INSTRUMENT_NOT_FOUND", "instrument state is missing");
        }
        if (instrument.maintenance().mode()
                        == com.surprising.aeron.protocol.CoreProtocolModels
                                .CoreInstrumentMaintenance.Mode.SETTLEMENT
                || instrument.maintenance().mode()
                        == com.surprising.aeron.protocol.CoreProtocolModels
                                .CoreInstrumentMaintenance.Mode.CLOSED) {
            throw new CoreStateRejectedException(
                    "LIFECYCLE_IN_PROGRESS", "fixed-price clearance has stopped funding");
        }
        int symbolId = identities.symbolId(instrument.instrumentIdValue());
        SystemFunds.FundingProgressRuntime previousProgress =
                accountBook.systemFunds().fundingProgress(symbolId);
        long fundingMark;
        if (previousProgress == null) {
            MarkPrice mark = accountBook.markPrice(symbolId);
            if (mark == null) {
                throw new CoreStateRejectedException(
                        "MARK_PRICE_NOT_FOUND", "funding requires mark price");
            }
            fundingMark = mark.markPriceTicks();
        } else fundingMark = previousProgress.markPriceTicks();
        int settleAssetId = identities.assetId(instrument.settleAsset());
        long previousSettlement = accountBook.systemFunds().fundingSettlement(symbolId);
        if (command.settlementId() <= previousSettlement) {
            throw new CoreStateRejectedException(
                    "STALE_SETTLEMENT_ID", "funding settlement id must increase");
        }
        if (previousProgress == null && command.cursorUserId() != 0)
            throw new CoreStateRejectedException(
                    "INVALID_COMMAND", "funding cursor must start at zero");
        if (previousProgress != null
                && (previousProgress.settlementId() != command.settlementId()
                        || previousProgress.instrument() != instrument
                        || previousProgress.fundingRatePpm() != command.fundingRatePpm()
                        || previousProgress.nextCursorUserId() != command.cursorUserId())) {
            throw new CoreStateRejectedException(
                    "INVALID_COMMAND", "funding cursor does not match progress");
        }
        if (reuse == null || !reuse.reusable())
            return new FundingWork(
                    command,
                    accountBook,
                    instrument,
                    symbolId,
                    settleAssetId,
                    fundingMark,
                    indexedUserIds);
        return reuse.reset(
                command,
                accountBook,
                instrument,
                symbolId,
                settleAssetId,
                fundingMark,
                indexedUserIds);
    }

    /** 命令槽持有的一页资金费工作及回执缓冲。Owner 推进异步阶段，账本选择用户并合并财库，账户 Lane 应用余额。发布回执后才跨线程读取。 */
    public static final class FundingWork extends SystemLedgerCommand {
        private ApplyFundingCommand command;
        private CoreInstrument instrument;
        private int symbolId, settleAssetId;
        private long fundingMark;
        private AccountExposureIndex.Page userPage;
        private Iterable<Long> indexedUserIds;
        private long laneMask;
        private LongArrayList[] usersByLane;

        /** 本页账户与账本交接的位置，代替三个顺序阶段标记的组合。 */
        private enum Phase {
            DISPATCH_ACCOUNTS,
            COLLECT_ACCOUNTS
        }

        private Phase phase;
        private FundingResult result;
        private LaneFundingResult[] laneResults;
        private final ArrayList<CoreFundingPaymentView> payments = new ArrayList<>();

        private FundingWork(
                ApplyFundingCommand command,
                AccountBook accountBook,
                CoreInstrument instrument,
                int symbolId,
                int settleAssetId,
                long fundingMark,
                Iterable<Long> indexedUserIds) {
            reset(
                    command,
                    accountBook,
                    instrument,
                    symbolId,
                    settleAssetId,
                    fundingMark,
                    indexedUserIds);
        }

        private FundingWork reset(
                ApplyFundingCommand command,
                AccountBook accountBook,
                CoreInstrument instrument,
                int symbolId,
                int settleAssetId,
                long fundingMark,
                Iterable<Long> indexedUserIds) {
            initializeLedgerCommand(accountBook);
            this.command = command;
            this.instrument = instrument;
            this.symbolId = symbolId;
            this.settleAssetId = settleAssetId;
            this.fundingMark = fundingMark;
            this.indexedUserIds = indexedUserIds;
            userPage = null;
            if (usersByLane == null
                    || usersByLane.length != accountBook.topology().accountLaneCount()) {
                usersByLane = new LongArrayList[accountBook.topology().accountLaneCount()];
                laneResults = new LaneFundingResult[usersByLane.length];
                for (int lane = 0; lane < usersByLane.length; lane++)
                    usersByLane[lane] = new LongArrayList();
            } else {
                for (LongArrayList users : usersByLane) users.clear();
            }
            laneMask = 0;
            phase = Phase.DISPATCH_ACCOUNTS;
            result = null;
            java.util.Arrays.fill(laneResults, null);
            payments.clear();
            selectAccountUsers();
            return this;
        }

        private void selectAccountUsers() {
            userPage =
                    AccountExposureIndex.Page.select(
                            indexedUserIds, command.cursorUserId(), command.maxUsers());
            ImmutableLongArrayList selectedUserIds = userPage.userIds();
            for (int index = 0; index < selectedUserIds.size(); index++) {
                long user = selectedUserIds.valueAt(index);
                int lane = accountBook.topology().accountLaneId(user);
                usersByLane[lane].add(user);
                laneMask |= 1L << lane;
            }
            indexedUserIds = null;
        }

        private Object applyLane(int laneId) {
            laneResults[laneId] =
                    FundingSettlementService.applyLane(
                            command,
                            usersByLane[laneId],
                            accountBook,
                            instrument,
                            symbolId,
                            settleAssetId,
                            fundingMark);
            return null;
        }

        public boolean poll() {
            accountBook.assertOwner();
            if (result != null) return true;
            if (phase == Phase.DISPATCH_ACCOUNTS) {
                phase = Phase.COLLECT_ACCOUNTS;
                if (laneMask != 0) accountBook.dispatchControlLanes(laneMask, this::applyLane);
            }
            if (phase == Phase.COLLECT_ACCOUNTS) {
                if (laneMask != 0 && !accountBook.pollControlLanes()) return false;
                for (int lane = 0; lane < usersByLane.length; lane++) {
                    if ((laneMask & (1L << lane)) == 0) continue;
                    LaneFundingResult receipt = laneResults[lane];
                    for (long userId : receipt.changedUserIds())
                        accountBook.markBalanceChanged(userId);
                }
                accountBook.requireRevisionCapacity();
                accountBook.dispatchLedgerCommand(this);
                requireLedgerAccepted();
                result = finishOwnerResult();
                return true;
            }
            return false;
        }

        public FundingResult result() {
            CoreGuards.rejectStateIf(result == null, "funding has not completed");
            return result;
        }

        @Override
        protected void applyLedger(SystemFunds ledger) {
            long fundingResidual = 0;
            boolean balancesChanged = false;
            for (LaneFundingResult receipt : laneResults) {
                if (receipt == null) continue;
                payments.addAll(receipt.payments());
                fundingResidual = Math.addExact(fundingResidual, receipt.fundingResidualUnits());
                balancesChanged |= !receipt.changedUserIds().isEmpty();
            }
            if (balancesChanged)
                ledger.setFundingResidual(
                        settleAssetId,
                        Math.addExact(ledger.fundingResidual(settleAssetId), fundingResidual));
            if (userPage.complete()) ledger.setFundingSettlement(symbolId, command.settlementId());
            else
                ledger.setFundingProgress(
                        symbolId,
                        new SystemFunds.FundingProgressRuntime(
                                command.settlementId(),
                                instrument,
                                command.fundingRatePpm(),
                                userPage.nextCursorUserId(),
                                fundingMark));
            payments.sort(java.util.Comparator.comparingLong(CoreFundingPaymentView::userId));
        }

        private FundingResult finishOwnerResult() {
            boolean complete = userPage.complete();
            accountBook.setMetadata(
                    accountBook.productLine(), Math.incrementExact(accountBook.revision()));
            return new FundingResult(
                    payments,
                    new CoreFundingProgressView(
                            command.settlementId(),
                            complete,
                            complete ? 0 : userPage.nextCursorUserId(),
                            userPage.userIds().size()));
        }
    }

    private static LaneFundingResult applyLane(
            ApplyFundingCommand command,
            LongArrayList selectedUserIds,
            AccountBook accountBook,
            CoreInstrument instrument,
            int symbolId,
            int settleAssetId,
            long markPriceTicks) {
        ProductTradingRules kernel = ProductTradingRules.forInstrument(instrument);
        ArrayList<CoreFundingPaymentView> payments = new ArrayList<>();
        ImmutableLongArrayList.Builder changedUserIds =
                new ImmutableLongArrayList.Builder(Math.min(16, selectedUserIds.size()));
        long fundingResidual = 0;
        for (int userIndex = 0; userIndex < selectedUserIds.size(); userIndex++) {
            long userId = selectedUserIds.get(userIndex);
            LongArrayList positionKeys =
                    accountBook.positionKeysForUserAndSymbolPrimitive(userId, symbolId);
            if (positionKeys.isEmpty()) continue;
            long requestedDelta = 0;
            for (int positionIndex = 0; positionIndex < positionKeys.size(); positionIndex++) {
                long positionKey = positionKeys.get(positionIndex);
                Position position = accountBook.position(positionKey);
                long positionDelta =
                        kernel.fundingDeltaUnits(
                                instrument,
                                position.signedQuantitySteps(),
                                markPriceTicks,
                                command.fundingRatePpm());
                requestedDelta = Math.addExact(requestedDelta, positionDelta);
            }
            AccountBalance balance = accountBook.balance(userId, settleAssetId);
            if (balance == null) {
                throw new CoreStateRejectedException(
                        "BALANCE_NOT_FOUND", "required balance is missing");
            }
            long appliedDelta =
                    requestedDelta >= 0
                            ? requestedDelta
                            : Math.negateExact(
                                    Math.min(
                                            balance.availableUnits(),
                                            Math.negateExact(requestedDelta)));
            if (appliedDelta != 0) {
                accountBook.replaceBalance(
                        new AccountBalance(
                                userId,
                                settleAssetId,
                                Math.addExact(balance.availableUnits(), appliedDelta),
                                balance.lockedUnits()));
                fundingResidual = Math.addExact(fundingResidual, Math.negateExact(appliedDelta));
                accountBook.advanceUserRevision(userId);
                changedUserIds.add(userId);
            }
            long debitRelief = Math.subtractExact(appliedDelta, requestedDelta);
            for (int positionIndex = 0; positionIndex < positionKeys.size(); positionIndex++) {
                long positionKey = positionKeys.get(positionIndex);
                Position position = accountBook.position(positionKey);
                long amount =
                        kernel.fundingDeltaUnits(
                                instrument,
                                position.signedQuantitySteps(),
                                markPriceTicks,
                                command.fundingRatePpm());
                if (amount < 0 && debitRelief > 0) {
                    long relief = Math.min(Math.negateExact(amount), debitRelief);
                    amount = Math.addExact(amount, relief);
                    debitRelief = Math.subtractExact(debitRelief, relief);
                }
                if (amount != 0) {
                    long notional =
                            PerpetualContractMath.notionalUnits(
                                    instrument.contractType(),
                                    position.signedQuantitySteps(),
                                    markPriceTicks,
                                    instrument.notionalMultiplierUnits(),
                                    instrument.priceTickUnits(),
                                    instrument.settleScaleUnits());
                    payments.add(
                            new CoreFundingPaymentView(
                                    command.settlementId(),
                                    userId,
                                    instrument.instrumentId(),
                                    position.marginMode(),
                                    position.positionSide(),
                                    instrument.settleAsset(),
                                    position.signedQuantitySteps(),
                                    notional,
                                    command.fundingRatePpm(),
                                    amount));
                }
            }
            CoreGuards.rejectStateIf(
                    debitRelief != 0, "runtime funding debit relief was not fully allocated");
        }
        return new LaneFundingResult(payments, changedUserIds.freeze(), fundingResidual);
    }

    /** 本页资金费结果：只读明细副本及全局分页进度。 */
    public record FundingResult(
            List<CoreFundingPaymentView> payments, CoreFundingProgressView progress) {
        public FundingResult {
            CoreGuards.rejectIf(
                    payments == null || progress == null, "invalid runtime funding result");
            payments = List.copyOf(payments);
        }
    }

    /** 单个账户 Lane 的收付明细、实际余额变化用户和财库差额。Lane 完成后才交给 Owner 与账本消费。 */
    private record LaneFundingResult(
            List<CoreFundingPaymentView> payments,
            ImmutableLongArrayList changedUserIds,
            long fundingResidualUnits) {}
}
