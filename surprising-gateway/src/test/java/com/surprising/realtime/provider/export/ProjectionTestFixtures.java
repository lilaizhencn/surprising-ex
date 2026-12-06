package com.surprising.realtime.provider.export;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.realtime.provider.export.repository.*;
import com.surprising.realtime.provider.export.service.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 只组装真实单表Repository和业务事务，测试不绕过生产Service或重复业务逻辑。 */
final class ProjectionTestFixtures {
    private ProjectionTestFixtures() {}

    static CommittedOrderProjectionService orders(
            JpaSqlOperations jdbc, PlatformTransactionManager manager) {
        var transaction = new TransactionTemplate(manager);
        return new CommittedOrderProjectionService(
                transaction,
                new CommittedOrderRepository(jdbc),
                new CommittedExecutionRepository(jdbc),
                new CommittedTriggerRepository(jdbc),
                new CommittedLiquidationRepository(jdbc),
                new CommittedCommandResultRepository(jdbc),
                new ProjectionWatermarkRepository(jdbc),
                new MarketMakerProjectionAccountsRepository(jdbc),
                new CommittedDeliveryLedgerRepository(jdbc),
                new CommittedFundingPageRepository(jdbc),
                new CommittedFundingPaymentRepository(jdbc),
                new CommittedFundingSettlementRepository(jdbc),
                statistics(jdbc, transaction),
                portfolio(jdbc, transaction),
                algos(jdbc, transaction),
                new CommittedFeeRepository(jdbc));
    }

    static CommittedTradingStatisticsService statistics(
            JpaSqlOperations jdbc, TransactionTemplate transaction) {
        return new CommittedTradingStatisticsService(
                new StatisticsCursorRepository(jdbc),
                new CommandStatisticsRepository(jdbc),
                new StatisticsSnapshotRepository(jdbc),
                new CommittedExecutionRepository(jdbc),
                transaction);
    }

    static CommittedPortfolioHistoryService portfolio(
            JpaSqlOperations jdbc, TransactionTemplate transaction) {
        return new CommittedPortfolioHistoryService(
                new PortfolioCutoffRepository(jdbc),
                new PortfolioCashFlowRepository(jdbc),
                new PortfolioEquityRepository(jdbc),
                new CommittedBalanceAdjustmentRepository(jdbc),
                transaction);
    }

    static CommittedAlgoProjectionService algos(
            JpaSqlOperations jdbc, TransactionTemplate transaction) {
        return new CommittedAlgoProjectionService(new CommittedAlgoRepository(jdbc), transaction);
    }
}
