package com.surprising.aeron.service.order;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.fee.FeePolicyBook;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.settlement.TradeSettlement;
import com.surprising.aeron.service.treasury.SystemFunds;
import java.util.List;
import java.util.UUID;
import lombok.Getter;
import lombok.experimental.Accessors;

@Accessors(fluent = true, chain = false)
public final class PlaceOrderCheckEvent extends OrderCheckEvent implements AccountTask {
    @Getter private long coreSequence;
    private long timestamp, position;
    @Getter private long userId;
    private UUID commandId;
    private SystemFunds.SettlementStatus settlementStatus;
    @Getter private int assetId;
    private AccountBook accountBook;
    private IdIndex identities;
    private com.surprising.aeron.service.market.MarkPrice decisionMark;
    private FeePolicyBook decisionPolicies;
    private long decisionTimestamp;
    private boolean matcherConsumed;

    public void prepareDecision(
            com.surprising.aeron.protocol.PlaceOrderCommand intent,
            com.surprising.aeron.service.instrument.CoreInstrument instrument,
            int symbolId,
            com.surprising.aeron.service.market.MarkPrice mark,
            FeePolicyBook policies,
            long timestamp) {
        CoreGuards.rejectIf(policies == null || timestamp <= 0, "invalid place decision input");
        initializeOrderIntent(intent, instrument, symbolId);
        decisionMark = mark;
        decisionPolicies = policies;
        decisionTimestamp = timestamp;
    }

    public PlaceOrderCheckEvent prepare(
            long coreSequence,
            long userId,
            UUID commandId,
            SystemFunds.SettlementStatus settlementStatus,
            int assetId,
            AccountBook accountBook,
            IdIndex identities,
            long timestamp,
            long position) {
        CoreGuards.rejectIf(
                timestamp < 0
                        || position < 0
                        || coreSequence <= 0
                        || userId <= 0
                        || intent() == null
                        || commandId == null
                        || symbolId() < 0
                        || assetId < 0
                        || settlementStatus == null
                        || accountBook == null,
                "invalid place admission event");
        this.coreSequence = coreSequence;
        this.timestamp = timestamp;
        this.position = position;
        this.userId = userId;
        this.commandId = commandId;
        openInterestSteps = 0;
        this.settlementStatus = settlementStatus;
        this.identities = identities;
        this.assetId = assetId;
        this.accountBook = accountBook;
        rejection = null;
        closeCapacityCancellations = List.of();
        completed = false;
        matcherConsumed = false;
        return this;
    }

    @Override
    public void clear() {
        CoreGuards.rejectStateIf(!complete(), "cannot recycle an incomplete place admission");
        CoreGuards.rejectStateIf(
                !matcherConsumed, "cannot recycle a place admission before matcher handoff");
        clearBaseOrderCheck();
        commandId = null;
        settlementStatus = null;
        accountBook = null;
        identities = null;
        decisionMark = null;
        decisionPolicies = null;
        decisionTimestamp = 0;
        matcherConsumed = false;
    }

    public void execute(AccountState lane) {
        CoreGuards.rejectStateIf(
                lane != accountBook.accountsForUser(userId),
                "place admission reached the wrong Account Lane");
        long preparedClientKey = 0;
        try {
            accountBook.enterAccountCommandScope(lane);
            try {
                boolean lifecycleSettled = settlementStatus.lifecycleSettled();
                boolean fundingInProgress = settlementStatus.fundingInProgress();
                if (!resolvedOrderInitialized())
                    OrderCheckService.resolvePrepared(
                            this,
                            decisionMark,
                            decisionPolicies,
                            userId,
                            decisionTimestamp,
                            lifecycleSettled);
                preparedClientKey =
                        IdIndex.clientKeyValue(
                                identities.prepareClientKeyInLane(lane, userId, clientOrderId()));
                long positionKey =
                        identities.findPositionKeyValueInLane(
                                lane, userId, instrument(), positionSide());
                int symbolId = symbolId();
                long requiredReservation =
                        OrderCheckService.requiredReservationPrepared(
                                accountBook,
                                lane,
                                userId,
                                this,
                                openInterestSteps,
                                preparedClientKey,
                                positionKey,
                                lifecycleSettled,
                                fundingInProgress);
                Position currentPosition = positionKey == 0 ? null : lane.position(positionKey);
                if (instrument().contractType().productLine().isDerivative()
                        && !reduceOnly()
                        && currentPosition != null
                        && currentPosition.signedQuantitySteps() != 0
                        && (currentPosition.signedQuantitySteps() > 0)
                                != (side()
                                        == com.surprising.aeron.protocol.CoreProtocolModels
                                                .CoreOrderSide.BUY)) {
                    closeCapacityCancellations =
                            Position.CloseCapacity.conflictsFor(
                                    lane,
                                    userId,
                                    symbolId,
                                    positionKey,
                                    positionSide(),
                                    side(),
                                    orderId(),
                                    quantitySteps());
                }
                var stpMode = accountBook.selfTradePreventionMode(userId);
                if (stpMode
                        == com.surprising.aeron.config.CoreRuntimeConfiguration
                                .SelfTradePreventionMode.CANCEL_AGGRESSOR) {
                    if (lane.hasCrossingOppositeOrder(
                            userId, symbolId, side(), matchingPriceTicks(), orderId(), orderId())) {
                        throw new CoreStateRejectedException(
                                "SELF_TRADE_PREVENTED",
                                "incoming order rejected by self-trade prevention");
                    }
                } else if (stpMode
                                == com.surprising.aeron.config.CoreRuntimeConfiguration
                                        .SelfTradePreventionMode.CANCEL_RESTING
                        || stpMode
                                == com.surprising.aeron.config.CoreRuntimeConfiguration
                                        .SelfTradePreventionMode.CANCEL_BOTH) {
                    closeCapacityCancellations =
                            lane.preMatchingCancellations(
                                    userId,
                                    symbolId,
                                    side(),
                                    matchingPriceTicks(),
                                    orderId(),
                                    orderId(),
                                    closeCapacityCancellations);
                }
                accountBook.placeOrderInLane(
                        lane,
                        userId,
                        this,
                        commandId,
                        requiredReservation,
                        preparedClientKey,
                        symbolId,
                        assetId,
                        coreSequence,
                        null,
                        timestamp,
                        position);
            } finally {
                accountBook.exitAccountCommandScope(lane);
            }
        } catch (CoreStateRejectedException
                | ArithmeticException
                | IllegalArgumentException failure) {
            identities.rollbackClientKeyInLane(lane, userId, clientOrderId(), preparedClientKey);
            rejection = failure;
        }
        lane.recordCommandOperation();
        completed = true;
    }

    public void discard() {
        CoreGuards.rejectStateIf(complete(), "completed place admission must be collected");
        clearBaseOrderCheck();
        commandId = null;
        settlementStatus = null;
        accountBook = null;
        identities = null;
        decisionMark = null;
        decisionPolicies = null;
        decisionTimestamp = 0;
        coreSequence = 0;
        userId = 0;
        matcherConsumed = false;
    }

    public void awaitMatcherReceipt(TradeSettlement target) {
        CoreGuards.rejectIf(target == null, "place admission target is required");
        CoreGuards.rejectStateIf(!completed, "place admission is incomplete");
        CoreResultCode resultCode =
                rejection == null
                        ? CoreResultCode.NONE
                        : rejection instanceof CoreStateRejectedException stateRejected
                                ? CoreResultCode.fromRejectionCode(stateRejected.code())
                                : rejection instanceof ArithmeticException
                                        ? CoreResultCode.ARITHMETIC_OVERFLOW
                                        : CoreResultCode.INVALID_COMMAND;
        target.orderCheckReceipt(orderId(), rejection == null, resultCode.wireCode());
        if (rejection == null) target.addOrderCheckCancellations(closeCapacityCancellations);
        matcherConsumed = true;
    }

    public boolean matcherConsumed() {
        return matcherConsumed;
    }

    public void cancelMatcherWait() {
        CoreGuards.rejectStateIf(
                !complete() || matcherConsumed, "invalid matcher admission cancellation");
        matcherConsumed = true;
    }

    public ResolvedPlaceOrder resolvedOrder() {
        CoreGuards.rejectStateIf(
                !complete() || !resolvedOrderInitialized() || rejection != null,
                "place admission is not accepted");
        return this;
    }

    public ResolvedPlaceOrder matchingOrder() {
        CoreGuards.rejectStateIf(intent() == null, "place admission is not prepared");
        return this;
    }
}
