package com.surprising.account.provider.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.account.provider.model.AccountHistoryPageQuery;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.jpa.JpaSqlOperations.RowMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SingleTableRepositoryBoundaryTest {

    @Test
    void accountLedgerRepositoryOnlyQueriesAccountLedgerTable() {
        JpaSqlOperations jdbcTemplate = emptyQueryJdbcTemplate();
        AccountLedgerRepository repository = new AccountLedgerRepository(jdbcTemplate);

        repository.page(null, null, null, new AccountHistoryPageQuery(100, null, true));

        String sql = capturedQuery(jdbcTemplate);
        assertThat(sql)
                .contains("FROM account_ledger_entries")
                .doesNotContain("account_product_ledger_entries");
    }

    @Test
    void productLedgerRepositoryOnlyQueriesProductLedgerTable() {
        JpaSqlOperations jdbcTemplate = emptyQueryJdbcTemplate();
        ProductLedgerRepository repository = new ProductLedgerRepository(jdbcTemplate);

        repository.page(null, null, null, null, new AccountHistoryPageQuery(100, null, true));

        String sql = capturedQuery(jdbcTemplate);
        assertThat(sql)
                .contains("FROM account_product_ledger_entries")
                .doesNotContain("account_ledger_entries");
    }

    @Test
    void adminBalanceAdjustmentRepositoryOnlyQueriesAdjustmentTable() {
        JpaSqlOperations jdbcTemplate = emptyQueryJdbcTemplate();
        BalanceAdjustmentRepository repository = new BalanceAdjustmentRepository(jdbcTemplate);

        repository.page(
                com.surprising.product.api.ProductLine.SPOT,
                null,
                null,
                null,
                null,
                null,
                null,
                new AccountHistoryPageQuery(100, null, true));

        String sql = capturedQuery(jdbcTemplate);
        assertThat(sql)
                .contains("FROM account_balance_adjustments")
                .doesNotContain("account_ledger_entries");
    }

    @Test
    void productTransferRepositoryOnlyQueriesProductTransferTable() {
        JpaSqlOperations jdbcTemplate = emptyQueryJdbcTemplate();
        ProductTransferRepository repository = new ProductTransferRepository(jdbcTemplate);

        repository.page(null, null, null, new AccountHistoryPageQuery(100, null, true));

        String sql = capturedQuery(jdbcTemplate);
        assertThat(sql)
                .contains("FROM account_product_transfers")
                .doesNotContain("account_product_ledger_entries");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static JpaSqlOperations emptyQueryJdbcTemplate() {
        JpaSqlOperations jdbcTemplate = mock(JpaSqlOperations.class);
        when(jdbcTemplate.query(any(String.class), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        return jdbcTemplate;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String capturedQuery(JpaSqlOperations jdbcTemplate) {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).query(sql.capture(), any(RowMapper.class), any(Object[].class));
        return sql.getValue();
    }
}
