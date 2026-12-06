package com.surprising.aeron.service.order;

import com.surprising.aeron.model.CoreStateModels.AssetBalance;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.instrument.CoreInstrument;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;

@NoArgsConstructor
@Accessors(fluent = true, chain = false)
public class ResolvedPlaceOrder {
    @Getter private PlaceOrderCommand intent;
    @Getter private CoreInstrument instrument;
    @Getter private int symbolId;
    private boolean resolved;
    @Getter private long matchingPriceTicks;
    @Getter private long reservationPriceTicks;
    @Getter private long markPriceTicks;
    @Getter private long indexPriceTicks;
    @Getter private long forwardPriceTicks;
    @Getter private ReservationKind reservationKind;
    @Getter private String reservationAsset;
    @Getter private long makerFeeRatePpm;
    @Getter private long takerFeeRatePpm;

    public ResolvedPlaceOrder(
            PlaceOrderCommand intent,
            CoreInstrument instrument,
            int symbolId,
            long matchingPriceTicks,
            long reservationPriceTicks,
            long markPriceTicks,
            long indexPriceTicks,
            long forwardPriceTicks,
            ReservationKind reservationKind,
            String reservationAsset,
            long makerFeeRatePpm,
            long takerFeeRatePpm) {
        initializeResolvedOrder(
                intent,
                instrument,
                symbolId,
                matchingPriceTicks,
                reservationPriceTicks,
                markPriceTicks,
                indexPriceTicks,
                forwardPriceTicks,
                reservationKind,
                reservationAsset,
                makerFeeRatePpm,
                takerFeeRatePpm);
    }

    public void clear() {
        clearResolvedOrder();
    }

    public final void initializeResolvedOrder(
            PlaceOrderCommand intent,
            CoreInstrument instrument,
            int symbolId,
            long matchingPriceTicks,
            long reservationPriceTicks,
            long markPriceTicks,
            long indexPriceTicks,
            long forwardPriceTicks,
            ReservationKind reservationKind,
            String reservationAsset,
            long makerFeeRatePpm,
            long takerFeeRatePpm) {
        boolean knownInstrumentAsset =
                reservationAsset == instrument.settleAsset()
                        || reservationAsset == instrument.quoteAsset()
                        || reservationAsset == instrument.baseAsset();
        if (resolved
                || intent == null
                || instrument == null
                || symbolId < 0
                || (this.intent != null
                        && (this.intent != intent
                                || this.instrument != instrument
                                || this.symbolId != symbolId))
                || matchingPriceTicks <= 0
                || reservationPriceTicks <= 0
                || markPriceTicks <= 0
                || indexPriceTicks < 0
                || forwardPriceTicks < 0
                || (forwardPriceTicks > 0 && indexPriceTicks == 0)
                || reservationKind == null
                || (!knownInstrumentAsset && CoreGuards.isBlank(reservationAsset))
                || makerFeeRatePpm < -1_000_000
                || makerFeeRatePpm > 1_000_000
                || takerFeeRatePpm < -1_000_000
                || takerFeeRatePpm > 1_000_000
                || makerFeeRatePpm > takerFeeRatePpm) {
            throw new IllegalArgumentException("invalid resolved place order");
        }
        // Owner 在投递前已固定路由身份，Lane 补决策时不能改写它。
        if (this.intent == null) initializeOrderIntent(intent, instrument, symbolId);
        this.matchingPriceTicks = matchingPriceTicks;
        this.reservationPriceTicks = reservationPriceTicks;
        this.markPriceTicks = markPriceTicks;
        this.indexPriceTicks = indexPriceTicks;
        this.forwardPriceTicks = forwardPriceTicks;
        this.reservationKind = reservationKind;
        this.reservationAsset =
                knownInstrumentAsset
                        ? reservationAsset
                        : AssetBalance.normalizeAsset(reservationAsset);
        this.makerFeeRatePpm = makerFeeRatePpm;
        this.takerFeeRatePpm = takerFeeRatePpm;
        resolved = true;
    }

    public final void initializeOrderIntent(
            PlaceOrderCommand intent, CoreInstrument instrument, int symbolId) {
        CoreGuards.rejectIf(
                this.intent != null
                        || intent == null
                        || instrument == null
                        || symbolId < 0
                        || !intent.instrumentId().equals(instrument.instrumentId()),
                "invalid order routing input");
        this.intent = intent;
        this.instrument = instrument;
        this.symbolId = symbolId;
    }

    public final void clearResolvedOrder() {
        intent = null;
        instrument = null;
        symbolId = 0;
        matchingPriceTicks = reservationPriceTicks = markPriceTicks = 0;
        indexPriceTicks = forwardPriceTicks = 0;
        reservationKind = null;
        reservationAsset = null;
        makerFeeRatePpm = takerFeeRatePpm = 0;
        resolved = false;
    }

    public final boolean resolvedOrderInitialized() {
        return resolved;
    }

    public long orderId() {
        return intent.orderId();
    }

    public String instrumentId() {
        return intent.instrumentId();
    }

    public com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide side() {
        return intent.side();
    }

    public long limitPriceTicks() {
        return intent.limitPriceTicks();
    }

    public long quantitySteps() {
        return intent.quantitySteps();
    }

    public boolean reduceOnly() {
        return intent.reduceOnly();
    }

    public com.surprising.aeron.protocol.CoreProtocolModels.CoreMarginMode marginMode() {
        return intent.marginMode();
    }

    public com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide positionSide() {
        return intent.positionSide();
    }

    public com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType orderType() {
        return intent.orderType();
    }

    public com.surprising.aeron.protocol.CoreProtocolModels.CoreTimeInForce timeInForce() {
        return intent.timeInForce();
    }

    public boolean postOnly() {
        return intent.postOnly();
    }

    public boolean hasIntent() {
        return intent != null;
    }

    public String clientOrderId() {
        return intent == null ? "" : intent.clientOrderId();
    }
}
