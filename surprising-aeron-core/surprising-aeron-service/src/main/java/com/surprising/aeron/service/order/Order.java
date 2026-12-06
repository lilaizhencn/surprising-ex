package com.surprising.aeron.service.order;

import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.product.api.ProductLine;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;

/**
 * 一个账户 Lane 持有的订单状态。Lane 可原位推进成交和终态，跨线程读取使用固定命令槽或快照。Owner
 * 消费命令回执做有序发布，不能保留活跃权威订单当只读镜像。构造约定：只为原对象池和命令槽工厂分配空存储，调用方随后必须完整初始化再作为订单使用。
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
@Accessors(fluent = true, chain = false)
public final class Order {
    @Getter private long orderId;
    @Getter private ProductLine productLine;
    @Getter private long userId;
    @Getter private int symbolId;
    @Getter private CoreInstrument instrument;
    @Getter private CoreOrderSide side;
    @Getter private long matchingPriceTicks;
    @Getter private long quantitySteps;
    @Getter private long executedQuantitySteps;
    @Getter private boolean reduceOnly;
    @Getter private CoreMarginMode marginMode;
    @Getter private CorePositionSide positionSide;
    @Getter private CoreOrderType orderType;
    @Getter private CoreTimeInForce timeInForce;
    @Getter private boolean postOnly;
    @Getter private String clientOrderId;
    @Getter private UUID commandId;
    @Getter private long makerFeeRatePpm;
    @Getter private long takerFeeRatePpm;
    @Getter private long cumulativeFeeUnits;
    @Getter private long executedValueHigh;
    @Getter private long executedValueLow;
    @Getter private long createdAtEpochMillis;
    @Getter private long updatedAtEpochMillis;
    @Getter private long clusterPosition;
    @Getter private CoreOrderStatus status;
    @Getter private long revision;
    private boolean mutable;

    public Order(
            long orderId,
            ProductLine productLine,
            long userId,
            int symbolId,
            CoreInstrument instrument,
            CoreOrderSide side,
            long matchingPriceTicks,
            long quantitySteps,
            long executedQuantitySteps,
            long remainingQuantitySteps,
            boolean reduceOnly,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreOrderType orderType,
            CoreTimeInForce timeInForce,
            boolean postOnly,
            String clientOrderId,
            UUID commandId,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long cumulativeFeeUnits,
            long createdAtEpochMillis,
            long updatedAtEpochMillis,
            long clusterPosition,
            CoreOrderStatus status,
            long revision) {
        this(
                orderId,
                productLine,
                userId,
                symbolId,
                instrument,
                side,
                matchingPriceTicks,
                quantitySteps,
                executedQuantitySteps,
                remainingQuantitySteps,
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                postOnly,
                clientOrderId,
                commandId,
                makerFeeRatePpm,
                takerFeeRatePpm,
                cumulativeFeeUnits,
                executedQuantitySteps == 0 ? 0 : -1,
                0,
                createdAtEpochMillis,
                updatedAtEpochMillis,
                clusterPosition,
                status,
                revision);
    }

    public Order(
            long orderId,
            ProductLine productLine,
            long userId,
            int symbolId,
            CoreInstrument instrument,
            CoreOrderSide side,
            long matchingPriceTicks,
            long quantitySteps,
            long executedQuantitySteps,
            long remainingQuantitySteps,
            boolean reduceOnly,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreOrderType orderType,
            CoreTimeInForce timeInForce,
            boolean postOnly,
            String clientOrderId,
            UUID commandId,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long cumulativeFeeUnits,
            long executedValueHigh,
            long executedValueLow,
            long createdAtEpochMillis,
            long updatedAtEpochMillis,
            long clusterPosition,
            CoreOrderStatus status,
            long revision) {
        if (orderId <= 0
                || productLine == null
                || userId <= 0
                || symbolId < 0
                || instrument == null
                || side == null
                || matchingPriceTicks < 0
                || quantitySteps <= 0
                || executedQuantitySteps < 0
                || remainingQuantitySteps < 0
                || Math.addExact(executedQuantitySteps, remainingQuantitySteps) != quantitySteps
                || marginMode == null
                || positionSide == null
                || orderType == null
                || timeInForce == null
                || clientOrderId == null
                || clientOrderId.length() > 64
                || commandId == null
                || createdAtEpochMillis < 0
                || updatedAtEpochMillis < createdAtEpochMillis
                || clusterPosition < 0
                || postOnly
                        && (orderType != CoreOrderType.LIMIT || timeInForce != CoreTimeInForce.GTX)
                || status == null
                || revision <= 0
                || status == CoreOrderStatus.OPEN && remainingQuantitySteps == 0) {
            throw new IllegalArgumentException("invalid runtime order");
        }
        this.orderId = orderId;
        this.productLine = productLine;
        this.userId = userId;
        this.symbolId = symbolId;
        this.instrument = instrument;
        this.side = side;
        this.matchingPriceTicks = matchingPriceTicks;
        this.quantitySteps = quantitySteps;
        this.executedQuantitySteps = executedQuantitySteps;
        this.reduceOnly = reduceOnly;
        this.marginMode = marginMode;
        this.positionSide = positionSide;
        this.orderType = orderType;
        this.timeInForce = timeInForce;
        this.postOnly = postOnly;
        this.clientOrderId = clientOrderId;
        this.commandId = commandId;
        this.makerFeeRatePpm = makerFeeRatePpm;
        this.takerFeeRatePpm = takerFeeRatePpm;
        this.cumulativeFeeUnits = cumulativeFeeUnits;
        this.executedValueHigh = executedValueHigh;
        this.executedValueLow = executedValueLow;
        this.createdAtEpochMillis = createdAtEpochMillis;
        this.updatedAtEpochMillis = updatedAtEpochMillis;
        this.clusterPosition = clusterPosition;
        this.status = status;
        this.revision = revision;
        this.mutable = true;
    }

    private Order(
            long orderId,
            ProductLine productLine,
            long userId,
            int symbolId,
            CoreInstrument instrument,
            CoreOrderSide side,
            long matchingPriceTicks,
            long quantitySteps,
            long executedQuantitySteps,
            long remainingQuantitySteps,
            boolean reduceOnly,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreOrderType orderType,
            CoreTimeInForce timeInForce,
            boolean postOnly,
            String clientOrderId,
            UUID commandId,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long cumulativeFeeUnits,
            long executedValueHigh,
            long executedValueLow,
            long createdAtEpochMillis,
            long updatedAtEpochMillis,
            long clusterPosition,
            CoreOrderStatus status,
            long revision,
            boolean mutable) {
        this(
                orderId,
                productLine,
                userId,
                symbolId,
                instrument,
                side,
                matchingPriceTicks,
                quantitySteps,
                executedQuantitySteps,
                remainingQuantitySteps,
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                postOnly,
                clientOrderId,
                commandId,
                makerFeeRatePpm,
                takerFeeRatePpm,
                cumulativeFeeUnits,
                executedValueHigh,
                executedValueLow,
                createdAtEpochMillis,
                updatedAtEpochMillis,
                clusterPosition,
                status,
                revision);
        this.mutable = mutable;
    }

    public Order(
            long orderId,
            long userId,
            int symbolId,
            CoreInstrument instrument,
            CoreOrderSide side,
            long priceTicks,
            boolean reduceOnly,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreOrderType orderType,
            CoreTimeInForce timeInForce,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long quantitySteps,
            long executedQuantitySteps,
            long remainingQuantitySteps,
            boolean canceled) {
        this(
                orderId,
                ProductLine.LINEAR_PERPETUAL,
                userId,
                symbolId,
                instrument,
                side,
                priceTicks,
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                makerFeeRatePpm,
                takerFeeRatePpm,
                quantitySteps,
                executedQuantitySteps,
                remainingQuantitySteps,
                canceled);
    }

    public Order(
            long orderId,
            ProductLine productLine,
            long userId,
            int symbolId,
            CoreInstrument instrument,
            CoreOrderSide side,
            long priceTicks,
            boolean reduceOnly,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreOrderType orderType,
            CoreTimeInForce timeInForce,
            long makerFeeRatePpm,
            long takerFeeRatePpm,
            long quantitySteps,
            long executedQuantitySteps,
            long remainingQuantitySteps,
            boolean canceled) {
        this(
                orderId,
                productLine,
                userId,
                symbolId,
                instrument,
                side,
                priceTicks,
                quantitySteps,
                executedQuantitySteps,
                remainingQuantitySteps,
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                false,
                "",
                new UUID(0, orderId),
                makerFeeRatePpm,
                takerFeeRatePpm,
                0,
                0,
                0,
                0,
                canceled ? CoreOrderStatus.CANCELED : CoreOrderStatus.OPEN,
                1);
    }

    public long priceTicks() {
        return productLine != ProductLine.SPOT && orderType == CoreOrderType.MARKET
                ? 0
                : matchingPriceTicks;
    }

    public long remainingQuantitySteps() {
        return Math.subtractExact(quantitySteps, executedQuantitySteps);
    }

    public boolean canceled() {
        return status.terminal();
    }

    public Order snapshot() {
        return new Order(
                orderId,
                productLine,
                userId,
                symbolId,
                instrument,
                side,
                matchingPriceTicks,
                quantitySteps,
                executedQuantitySteps,
                remainingQuantitySteps(),
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                postOnly,
                clientOrderId,
                commandId,
                makerFeeRatePpm,
                takerFeeRatePpm,
                cumulativeFeeUnits,
                executedValueHigh,
                executedValueLow,
                createdAtEpochMillis,
                updatedAtEpochMillis,
                clusterPosition,
                status,
                revision,
                false);
    }

    public Order copyIntoCommandSlot(Order target) {
        if (target == null) {
            target = new Order();
            target.commandSlotValue = true;
        }
        CoreGuards.rejectIf(!target.commandSlotValue, "order copy target is not a command slot");
        copyStateTo(target);
        target.mutable = false;
        return target;
    }

    public void requireFrozenMatcherInput(long userId) {
        CoreGuards.rejectIf(
                mutable
                        || this.userId != userId
                        || orderId <= 0
                        || instrument == null
                        || remainingQuantitySteps() <= 0
                        || matchingPriceTicks <= 0,
                "matcher requires a frozen order with remaining quantity for this user");
    }

    public void restoreCapturedValue(Order before) {
        CoreGuards.rejectStateIf(
                !mutable
                        || commandSlotValue
                        || before == null
                        || before.mutable
                        || before.commandSlotValue
                        || orderId != before.orderId,
                "invalid authoritative order restoration");
        before.copyStateTo(this);
    }

    private void copyStateTo(Order target) {
        target.orderId = orderId;
        target.productLine = productLine;
        target.userId = userId;
        target.symbolId = symbolId;
        target.instrument = instrument;
        target.side = side;
        target.matchingPriceTicks = matchingPriceTicks;
        target.quantitySteps = quantitySteps;
        target.reduceOnly = reduceOnly;
        target.marginMode = marginMode;
        target.positionSide = positionSide;
        target.orderType = orderType;
        target.timeInForce = timeInForce;
        target.postOnly = postOnly;
        target.clientOrderId = clientOrderId;
        target.commandId = commandId;
        target.makerFeeRatePpm = makerFeeRatePpm;
        target.takerFeeRatePpm = takerFeeRatePpm;
        target.executedQuantitySteps = executedQuantitySteps;
        target.cumulativeFeeUnits = cumulativeFeeUnits;
        target.executedValueHigh = executedValueHigh;
        target.executedValueLow = executedValueLow;
        target.createdAtEpochMillis = createdAtEpochMillis;
        target.updatedAtEpochMillis = updatedAtEpochMillis;
        target.clusterPosition = clusterPosition;
        target.status = status;
        target.revision = revision;
        target.cachedPositionKey = cachedPositionKey;
    }

    public void clearCommandSlot() {
        CoreGuards.rejectStateIf(
                !commandSlotValue, "cannot clear an authoritative order as a command slot");
        productLine = null;
        instrument = null;
        side = null;
        marginMode = null;
        positionSide = null;
        orderType = null;
        timeInForce = null;
        clientOrderId = null;
        commandId = null;
        status = null;
        orderId = userId = revision = cachedPositionKey = 0;
    }

    @Getter private boolean commandSlotValue;
    private boolean pooledAuthority;
    @Getter private long retiredAfterSequence;
    private long cachedPositionKey;
    private OrderFundsReservation reservationSlot;
    private boolean reservationPrepared;

    public long positionIdentityKey() {
        long key = cachedPositionKey;
        if (key == 0) {
            key = IdIndex.positionIdentityKey(userId, instrument.instrumentId(), positionSide);
            cachedPositionKey = key;
        }
        return key;
    }

    public static Order prepareCommandOrder(
            Order target,
            ProductLine product,
            long userId,
            ResolvedPlaceOrder intent,
            UUID commandId,
            int symbolId,
            long timestamp,
            long position) {
        if (target == null) {
            target = new Order();
            target.commandSlotValue = true;
        }
        CoreGuards.rejectStateIf(!target.commandSlotValue, "order is not a command slot");
        initializeOrderCheck(
                target, product, userId, intent, commandId, symbolId, timestamp, position);
        target.mutable = false;
        return target;
    }

    public static Order preparePooled(
            Order target,
            ProductLine product,
            long userId,
            ResolvedPlaceOrder intent,
            UUID commandId,
            int symbolId,
            long timestamp,
            long position) {
        CoreGuards.rejectIf(
                intent == null
                        || commandId == null
                        || userId <= 0
                        || symbolId < 0
                        || timestamp < 0
                        || position < 0,
                "invalid pooled order admission");
        if (target == null) {
            target = new Order();
            target.pooledAuthority = true;
        }
        CoreGuards.rejectStateIf(
                !target.pooledAuthority || target.commandSlotValue,
                "order is not a Lane pool value");
        initializeOrderCheck(
                target, product, userId, intent, commandId, symbolId, timestamp, position);
        return target;
    }

    private static void initializeOrderCheck(
            Order target,
            ProductLine product,
            long userId,
            ResolvedPlaceOrder intent,
            UUID commandId,
            int symbolId,
            long timestamp,
            long position) {
        CoreGuards.rejectIf(
                intent == null
                        || commandId == null
                        || product == null
                        || userId <= 0
                        || symbolId < 0
                        || timestamp < 0
                        || position < 0,
                "invalid order admission");
        target.orderId = intent.orderId();
        target.productLine = product;
        target.userId = userId;
        target.symbolId = symbolId;
        target.instrument = intent.instrument();
        target.side = intent.side();
        target.matchingPriceTicks = intent.matchingPriceTicks();
        target.quantitySteps = intent.quantitySteps();
        target.executedQuantitySteps =
                target.cumulativeFeeUnits = target.executedValueHigh = target.executedValueLow = 0;
        target.reduceOnly = intent.reduceOnly();
        target.marginMode = intent.marginMode();
        target.positionSide = intent.positionSide();
        target.orderType = intent.orderType();
        target.timeInForce = intent.timeInForce();
        target.postOnly = intent.postOnly();
        target.clientOrderId = intent.clientOrderId();
        target.commandId = commandId;
        target.makerFeeRatePpm = intent.makerFeeRatePpm();
        target.takerFeeRatePpm = intent.takerFeeRatePpm();
        target.createdAtEpochMillis = target.updatedAtEpochMillis = timestamp;
        target.clusterPosition = position;
        target.status = CoreOrderStatus.OPEN;
        target.revision = 1;
        target.mutable = true;
        target.retiredAfterSequence = 0;
        target.cachedPositionKey = 0;
        target.reservationPrepared = false;
    }

    public OrderFundsReservation prepareReservation(
            com.surprising.aeron.protocol.CoreProtocolModels.ReservationKind kind,
            int assetId,
            long reservedUnits) {
        if (!pooledAuthority)
            return new OrderFundsReservation(
                    orderId, userId, symbolId, kind, assetId, reservedUnits, 0, 0, quantitySteps);
        CoreGuards.rejectStateIf(
                retiredAfterSequence != 0 || reservationPrepared,
                "reservation is already prepared or its order is retired");
        reservationSlot =
                OrderFundsReservation.prepareForOrderSlot(
                        reservationSlot,
                        orderId,
                        userId,
                        symbolId,
                        kind,
                        assetId,
                        reservedUnits,
                        quantitySteps);
        reservationPrepared = true;
        return reservationSlot;
    }

    public boolean retireForReuse(long sequence) {
        if (!pooledAuthority) return false;
        CoreGuards.rejectStateIf(
                sequence <= 0 || retiredAfterSequence != 0, "invalid order retirement");
        retiredAfterSequence = sequence;
        return true;
    }

    public void clearRetiredReferences() {
        CoreGuards.rejectStateIf(
                !pooledAuthority || retiredAfterSequence == 0, "order was not retired");
        clientOrderId = null;
        commandId = null;
        instrument = null;
        productLine = null;
        cachedPositionKey = 0;
    }

    public Order laneValue() {
        return mutable ? this : mutableCopy();
    }

    private Order mutableCopy() {
        return new Order(
                orderId,
                productLine,
                userId,
                symbolId,
                instrument,
                side,
                matchingPriceTicks,
                quantitySteps,
                executedQuantitySteps,
                remainingQuantitySteps(),
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                postOnly,
                clientOrderId,
                commandId,
                makerFeeRatePpm,
                takerFeeRatePpm,
                cumulativeFeeUnits,
                executedValueHigh,
                executedValueLow,
                createdAtEpochMillis,
                updatedAtEpochMillis,
                clusterPosition,
                status,
                revision);
    }

    public Order publicationValue() {
        return mutable ? snapshot() : this;
    }

    public void applyFillInPlace(
            long executed,
            long remaining,
            long feeUnits,
            CoreOrderStatus nextStatus,
            long nextRevision,
            long commitTimestamp,
            long commitPosition) {
        CoreGuards.rejectIf(
                executed < 0
                        || remaining < 0
                        || Math.addExact(executed, remaining) != quantitySteps
                        || nextStatus == null
                        || nextRevision <= 0
                        || commitTimestamp < -1
                        || commitPosition < -1
                        || commitTimestamp >= 0 && commitPosition < 0,
                "invalid runtime order execution");
        executedQuantitySteps = executed;
        cumulativeFeeUnits = Math.addExact(cumulativeFeeUnits, feeUnits);
        if (commitTimestamp >= 0) {
            if (createdAtEpochMillis == 0) createdAtEpochMillis = commitTimestamp;
            updatedAtEpochMillis = commitTimestamp;
            clusterPosition = commitPosition;
        }
        status = nextStatus;
        revision = nextRevision;
    }

    public void applyStatusInPlace(
            CoreOrderStatus nextStatus,
            long nextRevision,
            long commitTimestamp,
            long commitPosition) {
        CoreGuards.rejectIf(
                nextStatus == null
                        || nextRevision <= 0
                        || commitTimestamp < -1
                        || commitPosition < -1
                        || commitTimestamp >= 0 && commitPosition < 0,
                "invalid runtime order execution");
        if (commitTimestamp >= 0) {
            if (createdAtEpochMillis == 0) createdAtEpochMillis = commitTimestamp;
            updatedAtEpochMillis = commitTimestamp;
            clusterPosition = commitPosition;
        }
        status = nextStatus;
        revision = nextRevision;
    }

    public void applyCommitMetadataInPlace(long timestamp, long position) {
        CoreGuards.rejectIf(timestamp < 0 || position < 0, "invalid runtime order metadata");
        if (createdAtEpochMillis == 0) createdAtEpochMillis = timestamp;
        updatedAtEpochMillis = timestamp;
        clusterPosition = position;
    }

    public void executionValue(long high, long low) {
        CoreGuards.rejectIf(high < -1, "invalid execution value");
        executedValueHigh = high;
        executedValueLow = low;
    }

    public Order withStatus(
            CoreOrderStatus nextStatus,
            long nextRevision,
            long commitTimestamp,
            long commitPosition) {
        return new Order(
                orderId,
                productLine,
                userId,
                symbolId,
                instrument,
                side,
                matchingPriceTicks,
                quantitySteps,
                executedQuantitySteps,
                remainingQuantitySteps(),
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                postOnly,
                clientOrderId,
                commandId,
                makerFeeRatePpm,
                takerFeeRatePpm,
                cumulativeFeeUnits,
                executedValueHigh,
                executedValueLow,
                createdAtEpochMillis == 0 && commitTimestamp >= 0
                        ? commitTimestamp
                        : createdAtEpochMillis,
                commitTimestamp < 0 ? updatedAtEpochMillis : commitTimestamp,
                commitTimestamp < 0 ? clusterPosition : commitPosition,
                nextStatus,
                nextRevision);
    }

    public Order withCommitMetadata(long timestamp, long position) {
        return new Order(
                orderId,
                productLine,
                userId,
                symbolId,
                instrument,
                side,
                matchingPriceTicks,
                quantitySteps,
                executedQuantitySteps,
                remainingQuantitySteps(),
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                postOnly,
                clientOrderId,
                commandId,
                makerFeeRatePpm,
                takerFeeRatePpm,
                cumulativeFeeUnits,
                executedValueHigh,
                executedValueLow,
                createdAtEpochMillis == 0 ? timestamp : createdAtEpochMillis,
                timestamp,
                position,
                status,
                revision);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof Order value)) return false;
        return orderId == value.orderId
                && userId == value.userId
                && symbolId == value.symbolId
                && instrument == value.instrument
                && matchingPriceTicks == value.matchingPriceTicks
                && quantitySteps == value.quantitySteps
                && executedQuantitySteps == value.executedQuantitySteps
                && reduceOnly == value.reduceOnly
                && postOnly == value.postOnly
                && makerFeeRatePpm == value.makerFeeRatePpm
                && takerFeeRatePpm == value.takerFeeRatePpm
                && cumulativeFeeUnits == value.cumulativeFeeUnits
                && executedValueHigh == value.executedValueHigh
                && executedValueLow == value.executedValueLow
                && createdAtEpochMillis == value.createdAtEpochMillis
                && updatedAtEpochMillis == value.updatedAtEpochMillis
                && clusterPosition == value.clusterPosition
                && revision == value.revision
                && productLine == value.productLine
                && side == value.side
                && marginMode == value.marginMode
                && positionSide == value.positionSide
                && orderType == value.orderType
                && timeInForce == value.timeInForce
                && status == value.status
                && Objects.equals(clientOrderId, value.clientOrderId)
                && Objects.equals(commandId, value.commandId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                orderId,
                productLine,
                userId,
                symbolId,
                System.identityHashCode(instrument),
                side,
                priceTicks(),
                matchingPriceTicks,
                quantitySteps,
                executedQuantitySteps,
                remainingQuantitySteps(),
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                postOnly,
                clientOrderId,
                commandId,
                makerFeeRatePpm,
                takerFeeRatePpm,
                cumulativeFeeUnits,
                executedValueHigh,
                executedValueLow,
                createdAtEpochMillis,
                updatedAtEpochMillis,
                clusterPosition,
                status,
                revision);
    }

    @Override
    public String toString() {
        return "Order[orderId="
                + orderId
                + ", productLine="
                + productLine
                + ", userId="
                + userId
                + ", symbolId="
                + symbolId
                + ", instrument="
                + instrument
                + ", side="
                + side
                + ", priceTicks="
                + priceTicks()
                + ", matchingPriceTicks="
                + matchingPriceTicks
                + ", quantitySteps="
                + quantitySteps
                + ", executedQuantitySteps="
                + executedQuantitySteps
                + ", remainingQuantitySteps="
                + remainingQuantitySteps()
                + ", status="
                + status
                + ", revision="
                + revision
                + "]";
    }
}
