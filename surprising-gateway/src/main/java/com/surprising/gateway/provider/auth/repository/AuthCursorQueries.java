package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.AuthPageQuery;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.*;
import java.util.function.*;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 包内游标分页查询辅助，消除各 Auth Repository 的重复排序解析与游标拼接样板。 */
final class AuthCursorQueries {
    private AuthCursorQueries() {}

    static AdminCursorPage.SortSpec resolveSort(
            List<AdminCursorPage.SortSpec> specs, AuthPageQuery query) {
        return specs.stream()
                .filter(s ->
                        s.field().equals(query.order().field())
                                && s.descending() == query.order().descending())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("unsupported native page order"));
    }

    static <T> AdminCursorPage.CursorPage<T> query(
            JdbcClient jdbc,
            String baseSql,
            AdminCursorPage.SortSpec sort,
            AdminCursorPage.Cursor cursor,
            int limit,
            Class<T> type,
            Function<T, Instant> tsExtractor,
            ToLongFunction<T> idExtractor,
            Object... filterArgs) {
        return query(
                jdbc,
                baseSql,
                sort,
                cursor,
                limit,
                JdbcRows.mapperFor(type),
                tsExtractor,
                idExtractor,
                filterArgs);
    }

    static <T> AdminCursorPage.CursorPage<T> query(
            JdbcClient jdbc,
            String baseSql,
            AdminCursorPage.SortSpec sort,
            AdminCursorPage.Cursor cursor,
            int limit,
            RowMapper<T> mapper,
            Function<T, Instant> tsExtractor,
            ToLongFunction<T> idExtractor,
            Object... filterArgs) {
        List<Object> args = new ArrayList<>(filterArgs.length + 4);
        Collections.addAll(args, filterArgs);
        AdminCursorPage.addCursorArgs(args, cursor);
        args.add(limit + 1);
        String sql =
                baseSql
                        + AdminCursorPage.seekCondition(sort, cursor)
                        + " ORDER BY %s %s, %s %s LIMIT ?"
                                .formatted(
                                        sort.column(),
                                        sort.directionSql(),
                                        sort.idColumn(),
                                        sort.directionSql());
        return AdminCursorPage.page(
                jdbc.sql(sql).params(JdbcRows.parameters(args.toArray())).query(mapper).list(),
                limit,
                sort,
                tsExtractor,
                idExtractor);
    }
}
