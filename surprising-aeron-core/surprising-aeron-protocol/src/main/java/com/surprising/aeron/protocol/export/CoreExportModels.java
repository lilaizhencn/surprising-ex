package com.surprising.aeron.protocol.export;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.math.BigInteger;
import java.util.*;

public final class CoreExportModels {
    private CoreExportModels() {}

    /** 本次已提交尝试的现金净差额及原始事后总额，使用十进制整数字符串。 */
    public record CommittedBalanceFlow(
            ProductLine product,
            long userId,
            UUID commandId,
            String asset,
            String amountUnits,
            String balanceAfterUnits,
            long clusterPosition,
            long occurredAt,
            TransferFundsCommand transfer) {}

    /** 一次已提交命令尝试的最终导出收据，含可空下单身份及有界批撤逐项结果。 */
    public record CommittedCommandResult(
            ProductLine product,
            long userId,
            UUID commandId,
            CoreMessageType commandType,
            String clientOrderId,
            String instrumentId,
            ResponseStatus status,
            CoreResultCode code,
            long appliedCommandCount,
            long clusterPosition,
            long occurredAt,
            List<CancelBatchItem> cancelResults) {
        public CommittedCommandResult {
            cancelResults = cancelResults == null ? List.of() : List.copyOf(cancelResults);
            CoreGuards.rejectIf(
                    cancelResults.size() > 50
                            || (!cancelResults.isEmpty()
                                    && commandType != CoreMessageType.CANCEL_ORDER_BATCH),
                    "invalid committed cancellation items");
            for (int i = 0; i < cancelResults.size(); i++)
                CoreGuards.rejectIf(
                        cancelResults.get(i).index() != i, "noncontiguous cancellation items");
            if (product == null
                    || userId <= 0
                    || commandId == null
                    || commandType == null
                    || commandType.kind() != WireMessageKind.COMMAND
                    || (status != ResponseStatus.APPLIED && status != ResponseStatus.REJECTED)
                    || code == null
                    || code == CoreResultCode.MATCHING_PENDING
                    || appliedCommandCount < 0
                    || clusterPosition <= 0
                    || occurredAt <= 0)
                throw new IllegalArgumentException("invalid committed command result");
        }

        /** 单个批撤请求的确定性结果，只有请求下标、订单身份、成功标记与结果码，不复制完整订单。 */
        public record CancelBatchItem(int index, long orderId, boolean success, String code) {
            public CancelBatchItem {
                CoreGuards.rejectIf(
                        index < 0
                                || orderId <= 0
                                || CoreGuards.isBlank(code)
                                || CoreResultCode.valueOf(code) == CoreResultCode.MATCHING_PENDING
                                || success != (CoreResultCode.valueOf(code) == CoreResultCode.NONE),
                        "invalid cancellation result item");
            }
        }
    }

    /** 当前有界交割页观察到的现金变化，列表复制后对外提供。 */
    public record CommittedDeliveryPage(
            ProductLine product,
            long occurredAt,
            SettleInstrumentCommand command,
            List<DeliveryCashFlow> cashFlows) {
        public CommittedDeliveryPage {
            cashFlows = cashFlows == null ? List.of() : List.copyOf(cashFlows);
            CoreGuards.rejectIf(
                    product == null
                            || !product.isDeliveryProduct()
                            || occurredAt <= 0
                            || command == null
                            || cashFlows.isEmpty()
                            || cashFlows.size() > command.maxUsers(),
                    "invalid committed delivery cash page");
            var users = new HashSet<Long>();
            for (var flow : cashFlows)
                if (!users.add(flow.userId()))
                    throw new IllegalArgumentException("duplicate delivery cash user");
        }

        /** 一个交割用户在本页实际发生的非零结算现金差额及结算后总额。 */
        public record DeliveryCashFlow(
                long userId, String asset, long amountUnits, long balanceAfterUnits) {
            public DeliveryCashFlow {
                CoreGuards.rejectIf(
                        userId <= 0
                                || CoreGuards.isBlank(asset)
                                || amountUnits == 0
                                || balanceAfterUnits < 0,
                        "invalid delivery cash flow");
            }
        }
    }

    /** 当前已提交资金费命令对应的进度和支付事实，列表属于本页结果。 */
    public record CommittedFundingPage(
            ProductLine product,
            long clusterPosition,
            long occurredAt,
            ApplyFundingCommand command,
            CoreFundingProgressView progress,
            String resultCode,
            List<CoreFundingPaymentView> payments) {
        public CommittedFundingPage {
            if (product == null
                    || !product.isFundingProduct()
                    || clusterPosition <= 0
                    || occurredAt <= 0
                    || command == null
                    || progress == null
                    || progress.settlementId() != command.settlementId()
                    || resultCode == null
                    || payments == null)
                throw new IllegalArgumentException("invalid committed funding page");
            payments = List.copyOf(payments);
            for (var payment : payments) {
                CoreGuards.rejectIf(
                        payment.settlementId() != command.settlementId()
                                || !payment.instrumentId().equals(command.instrumentId())
                                || payment.fundingRatePpm() != command.fundingRatePpm(),
                        "funding payment does not belong to committed command");
            }
        }
    }

    /** 权益物化结果；本类只校验时间参数，不能自行证明前缀完整。 */
    public record CommittedPortfolioSnapshot(
            ProductLine productLine,
            long asOfEpochMillis,
            long sourceTimestamp,
            Map<Long, UserEquity> users) {
        public CommittedPortfolioSnapshot {
            CoreGuards.rejectIf(
                    productLine == null
                            || asOfEpochMillis <= 0
                            || sourceTimestamp < 0
                            || sourceTimestamp > asOfEpochMillis,
                    "invalid committed portfolio time");
            users = users == null ? Map.of() : Map.copyOf(users);
        }

        /** 一个用户的完整性标记及单资产金额文本。Map 固定不可修改，完整性为 false 时可能含余额或部分持仓值，不能据此发布完整净权益。 */
        public record UserEquity(boolean complete, Map<String, String> netAssetUnits) {
            public UserEquity {
                netAssetUnits = netAssetUnits == null ? Map.of() : Map.copyOf(netAssetUnits);
            }
        }
    }

    /** 交易活动汇总。 */
    public record CommittedTradingActivity(
            long openOrders,
            long usersWithPositions,
            long openPositions,
            long pendingTriggers,
            long expiredPendingTriggers,
            List<Instrument> instruments) {
        public CommittedTradingActivity {
            instruments = instruments == null ? List.of() : List.copyOf(instruments);
        }

        /** 单个币对的挂单及非空持仓统计。数量使用任意精度整数求和，多空分别以正的绝对步数累计。 */
        public record Instrument(
                String instrumentId,
                long openOrders,
                BigInteger openQuantitySteps,
                long openPositions,
                long users,
                long longPositions,
                long shortPositions,
                BigInteger longQuantitySteps,
                BigInteger shortQuantitySteps) {}
    }

    /** Core 异步导出到 Kafka 的已提交投影增量批次（无状态 Gateway 消费后直接落库）。 */
    public record CoreProjectionBatchEvent(
            ProductLine product,
            long exportSequence,
            long clusterPosition,
            long occurredAt,
            List<RealtimeFrame> orderChanges,
            List<CommittedCommandResult> commandResults,
            List<CoreAlgoOrderView> algoChanges,
            List<CommittedBalanceFlow> balanceFlows,
            List<LiquidationChange> liquidationChanges,
            List<CoreTradeFeeObservation> feeObservations,
            List<CommittedFundingPage> fundingPages,
            List<CommittedDeliveryPage> deliveryPages,
            List<PortfolioCutoffEvent> portfolioCutoffs,
            StatisticsEvent statistics) {
        public CoreProjectionBatchEvent {
            orderChanges = orderChanges == null ? List.of() : List.copyOf(orderChanges);
            commandResults = commandResults == null ? List.of() : List.copyOf(commandResults);
            algoChanges = algoChanges == null ? List.of() : List.copyOf(algoChanges);
            balanceFlows = balanceFlows == null ? List.of() : List.copyOf(balanceFlows);
            liquidationChanges =
                    liquidationChanges == null ? List.of() : List.copyOf(liquidationChanges);
            feeObservations = feeObservations == null ? List.of() : List.copyOf(feeObservations);
            fundingPages = fundingPages == null ? List.of() : List.copyOf(fundingPages);
            deliveryPages = deliveryPages == null ? List.of() : List.copyOf(deliveryPages);
            portfolioCutoffs = portfolioCutoffs == null ? List.of() : List.copyOf(portfolioCutoffs);
        }

        public static String projectionTopic(ProductLine product) {
            return "surprising-core-projection-" + product.name();
        }

        public record PortfolioCutoffEvent(
                CommittedPortfolioSnapshot snapshot,
                long clusterPosition,
                long exportSequence,
                long coveredFrom,
                boolean opening) {}

        public record StatisticsEvent(
                CommittedTradingActivity activity,
                long clusterPosition,
                long exportSequence,
                long occurredAt) {}
    }

    /** 原已提交日志位置、业务时间和不可变强平后值，不复制账户状态。 */
    public record LiquidationChange(LiquidationOrder state, long logPosition, long occurredAt) {}

    /** 强平单不可变投影视图（协议层扁平化字段，不依赖服务内部状态类型）。 */
    public record LiquidationOrder(
            long liquidationId,
            long userId,
            String instrumentId,
            String contractTypeCode,
            String settleAsset,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            long triggerPriceSequence,
            long signedQuantitySteps,
            long closeQuantitySteps,
            long executionPriceTicks,
            long liquidationFeeRatePpm,
            long liquidationFeeUnits,
            String status) {
        public LiquidationOrder {
            if (liquidationId <= 0
                    || userId <= 0
                    || CoreGuards.isBlank(instrumentId)
                    || CoreGuards.isBlank(contractTypeCode)
                    || CoreGuards.isBlank(settleAsset)
                    || marginMode == null
                    || positionSide == null
                    || triggerPriceSequence <= 0
                    || signedQuantitySteps == 0
                    || closeQuantitySteps <= 0
                    || closeQuantitySteps > Math.absExact(signedQuantitySteps)
                    || executionPriceTicks < 0
                    || liquidationFeeRatePpm < 0
                    || liquidationFeeRatePpm > 1_000_000
                    || liquidationFeeUnits < 0
                    || CoreGuards.isBlank(status)) {
                throw new IllegalArgumentException("invalid liquidation projection");
            }
        }
    }
}
