package com.surprising.gateway.provider.telegram.bot.broadcast;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class TelegramBroadcastRepositoryTest {
    @Test
    void remembersOnlySuccessfulWritesAndRechecksAfterThirtySeconds() {
        var client = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, org.mockito.Mockito.RETURNS_SELF);
        when(client.sql(any(String.class))).thenReturn(statement);

        var now = new AtomicLong();
        var repository = new TelegramBroadcastRepository(client, now::get);
        repository.rememberChat("88", 88);
        repository.rememberChat("88", 88);
        verify(client).sql(contains("IS DISTINCT FROM"));
        verify(statement).params("88", 88L);
        verify(statement).update();
        repository.rememberChat("88", 99);
        verify(statement).params(eq("88"), eq(99L));
        now.set(java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
        repository.rememberChat("88", 99);
        verify(statement, times(2)).params(eq("88"), eq(99L));
    }

    @Test
    void failedWriteAndTransactionalWriteCannotPoisonMemo() {
        var client = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, org.mockito.Mockito.RETURNS_SELF);
        when(client.sql(any(String.class))).thenReturn(statement);

        var repository = new TelegramBroadcastRepository(client, () -> 0L);
        when(statement.update()).thenThrow(new IllegalStateException("offline")).thenReturn(1);
        assertThatThrownBy(() -> repository.rememberChat("88", 88))
                .isInstanceOf(IllegalStateException.class);
        repository.rememberChat("88", 88);
        repository.rememberChat("88", 88);
        verify(statement, times(2)).params(eq("88"), eq(88L));
        org.springframework.transaction.support.TransactionSynchronizationManager
                .setActualTransactionActive(true);
        try {
            repository.rememberChat("99", 99);
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .setActualTransactionActive(false);
        }
        repository.rememberChat("99", 99);
        verify(statement, times(2)).params(eq("99"), eq(99L));
    }

    @Test
    void memoIsBoundedAndIndependentAcrossNodes() {
        var client = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, org.mockito.Mockito.RETURNS_SELF);
        when(client.sql(any(String.class))).thenReturn(statement);

        var first = new TelegramBroadcastRepository(client, () -> 0L);
        var second = new TelegramBroadcastRepository(client, () -> 0L);
        for (int i = 0; i <= 4096; i++) first.rememberChat("u" + i, i);
        first.rememberChat("u0", 0);
        second.rememberChat("u0", 0);
        verify(statement, times(3)).params(eq("u0"), eq(0L));
    }

    @Test
    void refreshLocksParentBeforeSingleAggregateAndDoesNotRecountFixedTotal() {
        var client = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, org.mockito.Mockito.RETURNS_SELF);
        when(client.sql(any(String.class))).thenReturn(statement);

        var query = mock(JdbcClient.MappedQuerySpec.class);
        when(statement.query(Long.class)).thenReturn(query);
        when(query.single()).thenReturn(7L);
        new TelegramBroadcastRepository(client).refresh(7);
        var order = inOrder(client, statement, query);
        order.verify(client).sql(contains("FOR UPDATE"));
        order.verify(statement).params(7L);
        order.verify(query).single();
        var sql = org.mockito.ArgumentCaptor.forClass(String.class);
        order.verify(client).sql(sql.capture());
        order.verify(statement).params(7L, 7L);
        order.verify(statement).update();
        assertThat(sql.getValue())
                .contains("FILTER", "FROM gateway_telegram_broadcast_recipients")
                .doesNotContain("recipient_count =", "EXISTS");
    }
}
