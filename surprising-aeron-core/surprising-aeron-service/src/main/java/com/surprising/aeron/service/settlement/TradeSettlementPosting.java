package com.surprising.aeron.service.settlement;

import com.surprising.aeron.service.order.*;

/** 下单步骤 4.2–4.6 的可复用结算事件；ready 还等待发布方交出租约，清理前须交出 changes。 */

/** 资金分录的所有者与子账类别。 */
public final class TradeSettlementPosting {
    private TradeSettlementPosting() {}

    /** 本条资金变化归谁：普通用户、做市账户、系统财库或系统外部。 */
    public enum OwnerKind {
        USER,
        MAKER,
        TREASURY,
        EXTERNAL;
    }

    /** 按用途区分资金变化的子账类别。 */
    public enum Subledger {
        AVAILABLE,
        LOCKED,
        RESERVATION,
        POSITION_MARGIN,
        FEE,
        INSURANCE,
        LIQUIDATION_FEE,
        FUNDING_RESIDUAL,
        ROUNDING_RESIDUAL,
        CLEARING_PNL,
        DEFICIT,
        EXTERNAL_ADJUSTMENT;
    }
}
