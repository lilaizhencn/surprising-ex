package com.surprising.realtime.provider.export;

import com.surprising.realtime.provider.export.repository.*;
import com.surprising.realtime.provider.export.service.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 只组装真实单表Repository和业务事务，测试不绕过生产Service或重复业务逻辑。 */
final class ProjectionTestFixtures {
    private ProjectionTestFixtures() {}

    static CommittedOrderProjectionService orders(
            JdbcTemplate jdbc, PlatformTransactionManager manager) {
        var transaction = new TransactionTemplate(manager);
        var sqlClient = JdbcClient.create(jdbc);
        return new CommittedOrderProjectionService(
                transaction,
                new CommittedOrderRepository(jdbc),
                new CommittedExecutionRepository(jdbc),
                new CommittedTriggerRepository(jdbc),
                new CommittedLiquidationRepository(jdbc),
                new CommittedCommandResultRepository(jdbc),
                new ProjectionWatermarkRepository(sqlClient),
                new MarketMakerProjectionAccountsRepository(sqlClient),
                new CommittedDeliveryLedgerRepository(sqlClient),
                new CommittedFundingPageRepository(sqlClient),
                new CommittedFundingPaymentRepository(jdbc),
                new CommittedFundingSettlementRepository(sqlClient),
                statistics(jdbc, transaction),
                portfolio(jdbc, transaction),
                algos(jdbc, transaction),
                new CommittedFeeRepository(sqlClient));
    }

    static CommittedTradingStatisticsService statistics(
            JdbcTemplate jdbc, TransactionTemplate transaction) {
        var sqlClient = JdbcClient.create(jdbc);
        return new CommittedTradingStatisticsService(
                new StatisticsCursorRepository(sqlClient),
                new CommandStatisticsRepository(jdbc),
                new StatisticsSnapshotRepository(sqlClient),
                new CommittedExecutionRepository(jdbc),
                transaction);
    }

    static CommittedPortfolioHistoryService portfolio(
            JdbcTemplate jdbc, TransactionTemplate transaction) {
        var sqlClient = JdbcClient.create(jdbc);
        return new CommittedPortfolioHistoryService(
                new PortfolioCutoffRepository(sqlClient),
                new PortfolioCashFlowRepository(jdbc),
                new PortfolioEquityRepository(jdbc),
                new CommittedBalanceAdjustmentRepository(sqlClient),
                transaction);
    }

    static CommittedAlgoProjectionService algos(
            JdbcTemplate jdbc, TransactionTemplate transaction) {
        return new CommittedAlgoProjectionService(new CommittedAlgoRepository(jdbc), transaction);
    }
}
