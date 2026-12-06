package com.surprising.trading.maintenance.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.util.UUID;

public final class MaintenanceModels {
    private MaintenanceModels() {}

    /** 持久命令身份与不可变请求，未知结果重试必须继续使用同一份请求。 */
    public record MaintenanceAction(
            String key, String requestJson, String resultJson, boolean completed) {}

    /** 持久化最终Core命令字节，重启/未知结果后以原身份与原载荷继续，不依赖命令对象的JSON属性。 */
    public record MaintenanceActionPlan(
            String kind, long userId, long entityId, byte[] commandPayload) {
        public MaintenanceActionPlan {
            commandPayload = commandPayload.clone();
        }

        @Override
        public byte[] commandPayload() {
            return commandPayload.clone();
        }
    }

    /** 已绑定的维护意图；价格与范围组合属于业务规则，Service在持久化前校验。 */
    public record MaintenanceCommand(
            UUID requestId,
            String instrumentId,
            @JsonFormat(shape = JsonFormat.Shape.STRING) long userId,
            Mode mode,
            @JsonFormat(shape = JsonFormat.Shape.STRING) long priceTicks,
            String reason) {
        public enum Mode {
            CANCEL,
            MARKET,
            LIMIT,
            SETTLEMENT
        }

        public void validate(ProductLine line) {
            if (line == ProductLine.SPOT && mode != Mode.CANCEL) {
                throw new IllegalArgumentException(
                        "spot supports cancellation only; balances are not positions");
            }
            if (userId < 0
                    || priceTicks < 0
                    || ((mode == Mode.LIMIT || mode == Mode.SETTLEMENT) != (priceTicks > 0))) {
                throw new IllegalArgumentException(
                        "LIMIT and SETTLEMENT require a positive priceTicks; other modes require"
                                + " zero");
            }
            Guards.rejectIf(
                    mode == Mode.SETTLEMENT && userId != 0,
                    "fixed-price settlement must clear the entire instrumentId");
        }
    }

    /** HTTP identifiers and quantities are strings to preserve all 64 bits in browsers. */
    public record MaintenanceTask(
            String id,
            ProductLine productLine,
            MaintenanceCommand request,
            String adminUserId,
            String status,
            String phase,
            @com.fasterxml.jackson.annotation.JsonIgnore long cursorUserId,
            @com.fasterxml.jackson.annotation.JsonIgnore int roundNo,
            @com.fasterxml.jackson.annotation.JsonIgnore long step,
            String error,
            String createdAt,
            String updatedAt) {
        public long taskId() {
            return Long.parseLong(id);
        }

        public long userId() {
            return request.userId();
        }

        public long priceTicks() {
            return request.priceTicks();
        }
    }
}
