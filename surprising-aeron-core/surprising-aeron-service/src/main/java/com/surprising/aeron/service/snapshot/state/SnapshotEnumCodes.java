package com.surprising.aeron.service.snapshot.state;

import com.surprising.aeron.model.*;
import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.*;
import com.surprising.instrument.api.model.*;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.product.api.ProductLine;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 快照和确定性业务表示使用的固定枚举编号表。每种业务枚举单独双向映射，已有数字保持不变，新增 Java 枚举不能靠改变 ordinal 混入历史快照。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class SnapshotEnumCodes {
    private static final ReservationKind[] RESERVATION_KINDS = {
        ReservationKind.SPOT_ASSET, ReservationKind.DERIVATIVE_MARGIN
    };
    private static final CoreMarginMode[] MARGIN_MODES = {
        CoreMarginMode.CROSS, CoreMarginMode.ISOLATED
    };
    private static final CorePositionSide[] POSITION_SIDES = {
        CorePositionSide.NET, CorePositionSide.LONG, CorePositionSide.SHORT
    };
    private static final ProductLine[] PRODUCT_LINES = {
        ProductLine.SPOT,
        ProductLine.LINEAR_PERPETUAL,
        ProductLine.INVERSE_PERPETUAL,
        ProductLine.LINEAR_DELIVERY,
        ProductLine.INVERSE_DELIVERY,
        ProductLine.OPTION
    };
    private static final CoreOrderSide[] ORDER_SIDES = {CoreOrderSide.BUY, CoreOrderSide.SELL};
    private static final CoreOrderType[] ORDER_TYPES = {CoreOrderType.LIMIT, CoreOrderType.MARKET};
    private static final CoreTimeInForce[] TIME_IN_FORCES = {
        CoreTimeInForce.GTC, CoreTimeInForce.IOC, CoreTimeInForce.FOK, CoreTimeInForce.GTX
    };
    private static final CoreOrderStatus[] ORDER_STATUSES = {
        CoreOrderStatus.OPEN,
        CoreOrderStatus.CANCELED,
        CoreOrderStatus.FILLED,
        CoreOrderStatus.REJECTED
    };
    private static final CoreLiquidationState.Status[] LIQUIDATION_STATUSES = {
        CoreLiquidationState.Status.PLANNED,
        CoreLiquidationState.Status.ORDERED,
        CoreLiquidationState.Status.COMPLETED,
        CoreLiquidationState.Status.INSURANCE_REQUIRED,
        CoreLiquidationState.Status.ADL_REQUIRED,
        CoreLiquidationState.Status.CANCELED
    };
    private static final CoreInstrumentMaintenance.Mode[] MAINTENANCE_MODES = {
        CoreInstrumentMaintenance.Mode.TRADING,
        CoreInstrumentMaintenance.Mode.REDUCE_ONLY,
        CoreInstrumentMaintenance.Mode.HALTED,
        CoreInstrumentMaintenance.Mode.SETTLEMENT,
        CoreInstrumentMaintenance.Mode.CLOSED
    };
    private static final CoreCancelAllAfterStatus[] CANCEL_ALL_AFTER_STATUSES = {
        CoreCancelAllAfterStatus.DISABLED,
        CoreCancelAllAfterStatus.ACTIVE,
        CoreCancelAllAfterStatus.TRIGGERING,
        CoreCancelAllAfterStatus.TRIGGERED
    };
    private static final CoreTriggerOrderType[] TRIGGER_ORDER_TYPES = {
        CoreTriggerOrderType.TAKE_PROFIT,
        CoreTriggerOrderType.STOP_LOSS,
        CoreTriggerOrderType.TRAILING_STOP
    };
    private static final CoreTriggerCondition[] TRIGGER_CONDITIONS = {
        CoreTriggerCondition.GREATER_OR_EQUAL, CoreTriggerCondition.LESS_OR_EQUAL
    };
    private static final CoreTriggerOrderStatus[] TRIGGER_ORDER_STATUSES = {
        CoreTriggerOrderStatus.PENDING,
        CoreTriggerOrderStatus.TRIGGERING,
        CoreTriggerOrderStatus.TRIGGERED,
        CoreTriggerOrderStatus.TRIGGER_FAILED,
        CoreTriggerOrderStatus.CANCELED,
        CoreTriggerOrderStatus.EXPIRED
    };
    private static final CoreTriggerPriceSource[] TRIGGER_PRICE_SOURCES = {
        CoreTriggerPriceSource.MARK, CoreTriggerPriceSource.LAST, CoreTriggerPriceSource.INDEX
    };
    private static final CorePositionMode[] POSITION_MODES = {
        CorePositionMode.ONE_WAY, CorePositionMode.HEDGE
    };
    private static final OptionType[] OPTION_TYPES = {OptionType.CALL, OptionType.PUT};
    private static final InstrumentStatus[] INSTRUMENT_STATUSES = {
        InstrumentStatus.PRE_TRADING,
        InstrumentStatus.TRADING,
        InstrumentStatus.HALT,
        InstrumentStatus.SETTLING,
        InstrumentStatus.CLOSED,
        InstrumentStatus.DRAFT
    };

    private static <E> E decode(E[] table, int code, String typeName) {
        if (code < 0 || code >= table.length) {
            throw new ProtocolException("unknown persisted " + typeName + " code: " + code);
        }
        return table[code];
    }

    public static int encode(ReservationKind v) {
        return switch (v) {
            case SPOT_ASSET -> 0;
            case DERIVATIVE_MARGIN -> 1;
        };
    }

    static ReservationKind readReservationKind(int v) {
        return decode(RESERVATION_KINDS, v, "ReservationKind");
    }

    public static int encode(CoreMarginMode v) {
        return switch (v) {
            case CROSS -> 0;
            case ISOLATED -> 1;
        };
    }

    static CoreMarginMode readCoreMarginMode(int v) {
        return decode(MARGIN_MODES, v, "CoreMarginMode");
    }

    public static int encode(CorePositionSide v) {
        return switch (v) {
            case NET -> 0;
            case LONG -> 1;
            case SHORT -> 2;
        };
    }

    static CorePositionSide readCorePositionSide(int v) {
        return decode(POSITION_SIDES, v, "CorePositionSide");
    }

    public static int encode(ProductLine v) {
        return switch (v) {
            case SPOT -> 0;
            case LINEAR_PERPETUAL -> 1;
            case INVERSE_PERPETUAL -> 2;
            case LINEAR_DELIVERY -> 3;
            case INVERSE_DELIVERY -> 4;
            case OPTION -> 5;
        };
    }

    static ProductLine readProductLine(int v) {
        return decode(PRODUCT_LINES, v, "ProductLine");
    }

    public static int encode(CoreOrderSide v) {
        return switch (v) {
            case BUY -> 0;
            case SELL -> 1;
        };
    }

    static CoreOrderSide readCoreOrderSide(int v) {
        return decode(ORDER_SIDES, v, "CoreOrderSide");
    }

    public static int encode(CoreOrderType v) {
        return switch (v) {
            case LIMIT -> 0;
            case MARKET -> 1;
        };
    }

    static CoreOrderType readCoreOrderType(int v) {
        return decode(ORDER_TYPES, v, "CoreOrderType");
    }

    public static int encode(CoreTimeInForce v) {
        return switch (v) {
            case GTC -> 0;
            case IOC -> 1;
            case FOK -> 2;
            case GTX -> 3;
        };
    }

    static CoreTimeInForce readCoreTimeInForce(int v) {
        return decode(TIME_IN_FORCES, v, "CoreTimeInForce");
    }

    public static int encode(CoreOrderStatus v) {
        return switch (v) {
            case OPEN -> 0;
            case CANCELED -> 1;
            case FILLED -> 2;
            case REJECTED -> 3;
        };
    }

    static CoreOrderStatus readCoreOrderStatus(int v) {
        return decode(ORDER_STATUSES, v, "CoreOrderStatus");
    }

    public static int encode(CoreRiskStatus v) {
        return switch (v) {
            case NORMAL -> 0;
            case WARNING -> 1;
            case LIQUIDATION -> 2;
        };
    }

    public static int encode(CoreLiquidationState.Status v) {
        return switch (v) {
            case PLANNED -> 0;
            case ORDERED -> 1;
            case COMPLETED -> 2;
            case INSURANCE_REQUIRED -> 3;
            case ADL_REQUIRED -> 4;
            case CANCELED -> 5;
        };
    }

    static CoreLiquidationState.Status readCoreLiquidationStateStatus(int v) {
        return decode(LIQUIDATION_STATUSES, v, "CoreLiquidationState.Status");
    }

    public static int encode(CoreInstrumentMaintenance.Mode v) {
        return switch (v) {
            case TRADING -> 0;
            case REDUCE_ONLY -> 1;
            case HALTED -> 2;
            case SETTLEMENT -> 3;
            case CLOSED -> 4;
        };
    }

    static CoreInstrumentMaintenance.Mode readCoreInstrumentMaintenanceMode(int v) {
        return decode(MAINTENANCE_MODES, v, "CoreInstrumentMaintenance.Mode");
    }

    public static int encode(CoreCancelAllAfterStatus v) {
        return switch (v) {
            case DISABLED -> 0;
            case ACTIVE -> 1;
            case TRIGGERING -> 2;
            case TRIGGERED -> 3;
        };
    }

    static CoreCancelAllAfterStatus readCoreCancelAllAfterStatus(int v) {
        return decode(CANCEL_ALL_AFTER_STATUSES, v, "CoreCancelAllAfterStatus");
    }

    public static int encode(CoreTriggerOrderType v) {
        return switch (v) {
            case TAKE_PROFIT -> 0;
            case STOP_LOSS -> 1;
            case TRAILING_STOP -> 2;
        };
    }

    static CoreTriggerOrderType readCoreTriggerOrderType(int v) {
        return decode(TRIGGER_ORDER_TYPES, v, "CoreTriggerOrderType");
    }

    public static int encode(CoreTriggerCondition v) {
        return switch (v) {
            case GREATER_OR_EQUAL -> 0;
            case LESS_OR_EQUAL -> 1;
        };
    }

    static CoreTriggerCondition readCoreTriggerCondition(int v) {
        return decode(TRIGGER_CONDITIONS, v, "CoreTriggerCondition");
    }

    public static int encode(CoreTriggerOrderStatus v) {
        return switch (v) {
            case PENDING -> 0;
            case TRIGGERING -> 1;
            case TRIGGERED -> 2;
            case TRIGGER_FAILED -> 3;
            case CANCELED -> 4;
            case EXPIRED -> 5;
        };
    }

    static CoreTriggerOrderStatus readCoreTriggerOrderStatus(int v) {
        return decode(TRIGGER_ORDER_STATUSES, v, "CoreTriggerOrderStatus");
    }

    public static int encode(CoreTriggerPriceSource v) {
        return switch (v) {
            case MARK -> 0;
            case LAST -> 1;
            case INDEX -> 2;
        };
    }

    static CoreTriggerPriceSource readCoreTriggerPriceSource(int v) {
        return decode(TRIGGER_PRICE_SOURCES, v, "CoreTriggerPriceSource");
    }

    public static int encode(CorePositionMode v) {
        return switch (v) {
            case ONE_WAY -> 0;
            case HEDGE -> 1;
        };
    }

    static CorePositionMode readCorePositionMode(int v) {
        return decode(POSITION_MODES, v, "CorePositionMode");
    }

    public static int encode(OptionType v) {
        return switch (v) {
            case CALL -> 0;
            case PUT -> 1;
        };
    }

    static OptionType readOptionType(int v) {
        return decode(OPTION_TYPES, v, "OptionType");
    }

    public static int encode(InstrumentStatus v) {
        return switch (v) {
            case PRE_TRADING -> 0;
            case TRADING -> 1;
            case HALT -> 2;
            case SETTLING -> 3;
            case CLOSED -> 4;
            case DRAFT -> 5;
        };
    }

    static InstrumentStatus readInstrumentStatus(int v) {
        return decode(INSTRUMENT_STATUSES, v, "InstrumentStatus");
    }
}
