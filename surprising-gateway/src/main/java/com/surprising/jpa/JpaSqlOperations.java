package com.surprising.jpa;

import com.surprising.trading.api.utils.Guards;
import jakarta.persistence.EntityManager;
import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.hibernate.Session;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.*;
import org.springframework.stereotype.Component;

/**
 * Spring Data JPA / Jakarta Persistence native SQL executor backed by {@link EntityManager}.
 *
 * <p>Executes PostgreSQL native SQL (UPSERT, CTE, advisory locks, SKIP LOCKED, batch writes)
 * directly on the active JPA {@link EntityManager} connection and transaction, replacing {@code
 * JdbcTemplate} / {@code NamedParameterJdbcTemplate} while preserving exact SQL semantics and
 * Spring {@link DataAccessException} translation.
 */
@Component
public class JpaSqlOperations {
    @FunctionalInterface
    public interface RowMapper<T> {
        T mapRow(ResultSet rs, int rowNum) throws SQLException;
    }

    @FunctionalInterface
    public interface RowCallbackHandler {
        void processRow(ResultSet rs) throws SQLException;
    }

    @FunctionalInterface
    public interface ParameterizedBatchSetter<T> {
        void setValues(PreparedStatement ps, T argument) throws SQLException;
    }

    @FunctionalInterface
    public interface BatchSetter {
        void setValues(PreparedStatement ps, int index) throws SQLException;

        default int getBatchSize() {
            return 0;
        }
    }

    @FunctionalInterface
    public interface ConnectionWork<T> {
        T doInConnection(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    public interface PreparedStatementCreator {
        PreparedStatement createPreparedStatement(Connection connection) throws SQLException;
    }

    private EntityManager entityManager;
    private final DataSource fallbackDataSource;
    private final int queryTimeoutSeconds;

    @Autowired
    public JpaSqlOperations(
            ObjectProvider<EntityManager> entityManagerProvider,
            ObjectProvider<DataSource> dataSourceProvider) {
        this.entityManager = entityManagerProvider.getIfAvailable();
        this.fallbackDataSource = dataSourceProvider.getIfAvailable();
        this.queryTimeoutSeconds = 0;
    }

    public JpaSqlOperations() {
        this.fallbackDataSource = null;
        this.queryTimeoutSeconds = 0;
    }

    public JpaSqlOperations(DataSource dataSource) {
        this(null, Objects.requireNonNull(dataSource, "dataSource"), 0);
    }

    private JpaSqlOperations(
            EntityManager entityManager, DataSource fallbackDataSource, int queryTimeoutSeconds) {
        this.entityManager = entityManager;
        this.fallbackDataSource = fallbackDataSource;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    public DataSource getDataSource() {
        return fallbackDataSource;
    }

    public int getQueryTimeout() {
        return queryTimeoutSeconds;
    }

    public static JpaSqlOperations forEntityManager(EntityManager entityManager) {
        return new JpaSqlOperations(
                Objects.requireNonNull(entityManager, "entityManager"), null, 0);
    }

    public static JpaSqlOperations forDataSource(DataSource dataSource) {
        return new JpaSqlOperations(null, Objects.requireNonNull(dataSource, "dataSource"), 0);
    }

    public JpaSqlOperations withQueryTimeout(int seconds) {
        return new JpaSqlOperations(
                this.entityManager, this.fallbackDataSource, Math.max(0, seconds));
    }

    public <T> T execute(ConnectionWork<T> work) {
        if (entityManager != null) {
            try {
                Session session = entityManager.unwrap(Session.class);
                return session.doReturningWork(conn -> {
                    try {
                        return work.doInConnection(conn);
                    } catch (SQLException ex) {
                        throw translate(ex);
                    }
                });
            } catch (DataAccessException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                if (ex.getCause() instanceof SQLException sqlEx) {
                    throw translate(sqlEx);
                }
                throw ex;
            }
        }
        if (fallbackDataSource != null) {
            try (Connection conn = fallbackDataSource.getConnection()) {
                return work.doInConnection(conn);
            } catch (SQLException ex) {
                throw translate(ex);
            }
        }
        throw new IllegalStateException(
                "JpaSqlOperations has neither EntityManager nor DataSource");
    }

    public void execute(String sql) {
        execute(conn -> {
            try (PreparedStatement ps = prepare(conn, sql)) {
                ps.execute();
                return null;
            }
        });
    }

    public int update(String sql, Object... args) {
        return execute(conn -> {
            try (PreparedStatement ps = prepare(conn, sql)) {
                bindArgs(ps, args);
                return ps.executeUpdate();
            }
        });
    }

    public int update(PreparedStatementCreator psc) {
        return execute(conn -> {
            try (PreparedStatement ps = psc.createPreparedStatement(conn)) {
                applyTimeout(ps);
                return ps.executeUpdate();
            }
        });
    }

    public int[] batchUpdate(String sql, List<Object[]> batchArgs) {
        if (Guards.isEmpty(batchArgs)) {
            return new int[0];
        }
        return execute(conn -> {
            try (PreparedStatement ps = prepare(conn, sql)) {
                for (Object[] args : batchArgs) {
                    bindArgs(ps, args);
                    ps.addBatch();
                }
                return ps.executeBatch();
            }
        });
    }

    public int[] batchUpdate(String sql, BatchSetter setter) {
        return batchUpdate(sql, setter.getBatchSize(), setter);
    }

    public int[] batchUpdate(String sql, int batchSize, BatchSetter setter) {
        if (batchSize <= 0) {
            return new int[0];
        }
        return execute(conn -> {
            try (PreparedStatement ps = prepare(conn, sql)) {
                for (int i = 0; i < batchSize; i++) {
                    setter.setValues(ps, i);
                    ps.addBatch();
                }
                return ps.executeBatch();
            }
        });
    }

    public <T> int[][] batchUpdate(
            String sql,
            Collection<T> batchArgs,
            int batchSize,
            ParameterizedBatchSetter<T> setter) {
        if (Guards.isEmpty(batchArgs)) {
            return new int[0][];
        }
        int effectiveBatch = batchSize <= 0 ? batchArgs.size() : batchSize;
        return execute(conn -> {
            List<int[]> chunks = new ArrayList<>();
            try (PreparedStatement ps = prepare(conn, sql)) {
                int count = 0;
                for (T item : batchArgs) {
                    setter.setValues(ps, item);
                    ps.addBatch();
                    if (++count % effectiveBatch == 0) {
                        chunks.add(ps.executeBatch());
                    }
                }
                if (count % effectiveBatch != 0) {
                    chunks.add(ps.executeBatch());
                }
            }
            return chunks.toArray(int[][]::new);
        });
    }

    public void query(String sql, RowCallbackHandler handler, Object... args) {
        execute(conn -> {
            try (PreparedStatement ps = prepare(conn, sql)) {
                bindArgs(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        handler.processRow(rs);
                    }
                    return null;
                }
            }
        });
    }

    public Map<String, Object> queryForMap(String sql, Object... args) {
        List<Map<String, Object>> rows = queryForList(sql, args);
        if (rows.isEmpty()) {
            throw new EmptyResultDataAccessException(1);
        }
        if (rows.size() > 1) {
            throw new IncorrectResultSizeDataAccessException(1, rows.size());
        }
        return rows.get(0);
    }

    public List<Map<String, Object>> queryForList(String sql, Object... args) {
        return query(
                sql,
                (rs, rowNum) -> {
                    var meta = rs.getMetaData();
                    int cols = meta.getColumnCount();
                    Map<String, Object> row = new java.util.LinkedHashMap<>(cols);
                    for (int c = 1; c <= cols; c++) {
                        row.put(meta.getColumnLabel(c), rs.getObject(c));
                    }
                    return row;
                },
                args);
    }

    public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
        return execute(conn -> {
            try (PreparedStatement ps = prepare(conn, sql)) {
                bindArgs(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    List<T> results = new ArrayList<>();
                    int rowNum = 0;
                    while (rs.next()) {
                        results.add(rowMapper.mapRow(rs, rowNum++));
                    }
                    return results;
                }
            }
        });
    }

    public <T> T queryForObject(String sql, RowMapper<T> rowMapper, Object... args) {
        List<T> rows = query(sql, rowMapper, args);
        if (rows.isEmpty()) {
            throw new EmptyResultDataAccessException(1);
        }
        if (rows.size() > 1) {
            throw new IncorrectResultSizeDataAccessException(1, rows.size());
        }
        return rows.get(0);
    }

    public final <T> Optional<T> queryOptional(String sql, RowMapper<T> rowMapper, Object... args) {
        List<T> rows = query(sql, rowMapper, args);
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    public final <T> List<T> query(String sql, Class<T> recordType, Object... args) {
        return query(sql, mapperFor(recordType), args);
    }

    public final <T> Optional<T> queryOptional(String sql, Class<T> recordType, Object... args) {
        return queryOptional(sql, mapperFor(recordType), args);
    }

    public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
        return queryForObject(sql, mapperFor(requiredType), args);
    }

    public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
        return query(sql, mapperFor(elementType), args);
    }

    public final <T> List<T> query(String namedSql, Map<String, ?> params, Class<T> recordType) {
        return queryNamed(namedSql, params, mapperFor(recordType));
    }

    public final <T> Optional<T> queryOptional(
            String namedSql, Map<String, ?> params, Class<T> recordType) {
        List<T> rows = queryNamed(namedSql, params, mapperFor(recordType));
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    public <T> List<T> query(String namedSql, Map<String, ?> params, RowMapper<T> rowMapper) {
        return queryNamed(namedSql, params, rowMapper);
    }

    public <T> List<T> queryForList(String namedSql, Map<String, ?> params, Class<T> elementType) {
        return queryNamedForList(namedSql, params, elementType);
    }

    public <T> T queryForObject(String namedSql, Map<String, ?> params, Class<T> requiredType) {
        return queryNamedForObject(namedSql, params, requiredType);
    }

    public int update(String namedSql, Map<String, ?> params) {
        return updateNamed(namedSql, params);
    }

    public <T> List<T> queryNamed(String namedSql, Map<String, ?> params, RowMapper<T> rowMapper) {
        ParsedNamedSql parsed = parseNamedSql(namedSql, params);
        return query(parsed.sql(), rowMapper, parsed.args());
    }

    public <T> List<T> queryNamedForList(
            String namedSql, Map<String, ?> params, Class<T> elementType) {
        ParsedNamedSql parsed = parseNamedSql(namedSql, params);
        return queryForList(parsed.sql(), elementType, parsed.args());
    }

    public <T> T queryNamedForObject(
            String namedSql, Map<String, ?> params, Class<T> requiredType) {
        ParsedNamedSql parsed = parseNamedSql(namedSql, params);
        return queryForObject(parsed.sql(), requiredType, parsed.args());
    }

    public int updateNamed(String namedSql, Map<String, ?> params) {
        ParsedNamedSql parsed = parseNamedSql(namedSql, params);
        return update(parsed.sql(), parsed.args());
    }

    public void advisoryLock(long lockId) {
        execute(conn -> {
            try (PreparedStatement ps = prepare(conn, "SELECT pg_advisory_xact_lock(?)")) {
                ps.setLong(1, lockId);
                ps.execute();
                return null;
            }
        });
    }

    public void advisoryLock(String lockKey) {
        execute(conn -> {
            try (PreparedStatement ps =
                    prepare(conn, "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
                ps.setString(1, lockKey);
                ps.execute();
                return null;
            }
        });
    }

    private PreparedStatement prepare(Connection conn, String sql) throws SQLException {
        PreparedStatement ps = conn.prepareStatement(sql);
        applyTimeout(ps);
        return ps;
    }

    private void applyTimeout(PreparedStatement ps) throws SQLException {
        if (queryTimeoutSeconds > 0) {
            ps.setQueryTimeout(queryTimeoutSeconds);
        }
    }

    private static void bindArgs(PreparedStatement ps, Object... args) throws SQLException {
        if (args == null) return;
        for (int i = 0; i < args.length; i++) {
            Object arg = args[i];
            int idx = i + 1;
            if (arg == null) {
                ps.setNull(idx, Types.NULL);
            } else if (arg instanceof Instant instant) {
                ps.setTimestamp(idx, Timestamp.from(instant));
            } else if (arg instanceof Enum<?> e) {
                ps.setString(idx, e.name());
            } else {
                ps.setObject(idx, arg);
            }
        }
    }

    private static final ClassValue<RowMapper<?>> RECORD_MAPPERS =
            new ClassValue<>() {
                @Override
                protected RowMapper<?> computeValue(Class<?> type) {
                    if (!type.isRecord()) {
                        return (rs, rowNum) -> readColumn(rs, 1, type);
                    }
                    RecordComponent[] comps = type.getRecordComponents();
                    Class<?>[] paramTypes = new Class<?>[comps.length];
                    String[] snakeNames = new String[comps.length];
                    String[] lowerNames = new String[comps.length];
                    for (int i = 0; i < comps.length; i++) {
                        paramTypes[i] = comps[i].getType();
                        String name = comps[i].getName();
                        lowerNames[i] = name.toLowerCase(Locale.ROOT);
                        snakeNames[i] = toSnakeCase(name);
                    }
                    Constructor<?> ctor;
                    try {
                        ctor = type.getDeclaredConstructor(paramTypes);
                        ctor.setAccessible(true);
                    } catch (NoSuchMethodException ex) {
                        throw new IllegalStateException(
                                "No canonical constructor for record " + type.getName(), ex);
                    }
                    return (rs, rowNum) -> {
                        ResultSetMetaData meta = rs.getMetaData();
                        int colCount = meta.getColumnCount();
                        Map<String, Integer> colIndex = new HashMap<>(colCount * 2);
                        for (int c = 1; c <= colCount; c++) {
                            colIndex.putIfAbsent(
                                    meta.getColumnLabel(c).toLowerCase(Locale.ROOT), c);
                        }
                        Object[] values = new Object[comps.length];
                        for (int i = 0; i < comps.length; i++) {
                            Integer idx = colIndex.get(snakeNames[i]);
                            if (idx == null) idx = colIndex.get(lowerNames[i]);
                            if (idx == null && colCount == comps.length) idx = i + 1;
                            values[i] =
                                    idx != null
                                            ? readColumn(rs, idx, paramTypes[i])
                                            : defaultPrimitive(paramTypes[i]);
                        }
                        try {
                            return ctor.newInstance(values);
                        } catch (ReflectiveOperationException ex) {
                            throw new SQLException(
                                    "Failed to instantiate record " + type.getName(), ex);
                        }
                    };
                }
            };

    public static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    public static Instant toInstant(ResultSet rs, String column) throws SQLException {
        return toInstant(rs.getTimestamp(column));
    }

    public static Long getNullableLong(ResultSet rs, String column) throws SQLException {
        Object val = rs.getObject(column);
        return val == null ? null : ((Number) val).longValue();
    }

    public static Integer getNullableInt(ResultSet rs, String column) throws SQLException {
        Object val = rs.getObject(column);
        return val == null ? null : ((Number) val).intValue();
    }

    public static <E extends Enum<E>> E getEnum(ResultSet rs, String column, Class<E> enumType)
            throws SQLException {
        String val = rs.getString(column);
        return Guards.isBlank(val) ? null : Enum.valueOf(enumType, val.trim());
    }

    public static <T> RowMapper<T> mapperFor(Class<T> type) {
        return (RowMapper<T>) RECORD_MAPPERS.get(type);
    }

    private static String toSnakeCase(String name) {
        StringBuilder sb = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0) sb.append('_');
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static Object defaultPrimitive(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == long.class) return 0L;
        if (type == int.class) return 0;
        if (type == boolean.class) return Boolean.FALSE;
        if (type == double.class) return 0.0d;
        if (type == float.class) return 0.0f;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        return '\0';
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> T readColumn(ResultSet rs, int index, Class<T> type) throws SQLException {
        Object val = rs.getObject(index);
        if (val == null) return (T) defaultPrimitive(type);
        if (type.isInstance(val)) return (T) val;
        if (type == Long.class || type == long.class)
            return (T) Long.valueOf(((Number) val).longValue());
        if (type == Integer.class || type == int.class)
            return (T) Integer.valueOf(((Number) val).intValue());
        if (type == Double.class || type == double.class)
            return (T) Double.valueOf(((Number) val).doubleValue());
        if (type == Boolean.class || type == boolean.class)
            return (T) Boolean.valueOf(rs.getBoolean(index));
        if (type == String.class) return (T) rs.getString(index);
        if (type == BigDecimal.class) return (T) rs.getBigDecimal(index);
        if (type == Timestamp.class) return (T) rs.getTimestamp(index);
        if (type == Instant.class) {
            Timestamp ts = rs.getTimestamp(index);
            return ts == null ? null : (T) ts.toInstant();
        }
        if (type == LocalDate.class) {
            java.sql.Date d = rs.getDate(index);
            return d == null ? null : (T) d.toLocalDate();
        }
        if (type == UUID.class) {
            return (T) (val instanceof UUID u ? u : UUID.fromString(val.toString()));
        }
        if (type.isEnum()) {
            return (T) Enum.valueOf((Class<? extends Enum>) type, val.toString().trim());
        }
        return rs.getObject(index, type);
    }

    private record ParsedNamedSql(String sql, Object[] args) {}

    private static ParsedNamedSql parseNamedSql(String sql, Map<String, ?> params) {
        StringBuilder out = new StringBuilder(sql.length());
        List<Object> args = new ArrayList<>();
        boolean inSingle = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                inSingle = !inSingle;
                out.append(c);
            } else if (!inSingle && c == ':' && i + 1 < sql.length() && sql.charAt(i + 1) == ':') {
                // PostgreSQL type cast (::uuid, ::jsonb, ::text)
                out.append("::");
                i++;
            } else if (!inSingle
                    && c == ':'
                    && i + 1 < sql.length()
                    && Character.isJavaIdentifierStart(sql.charAt(i + 1))) {
                int start = i + 1;
                int end = start;
                while (end < sql.length()
                        && (Character.isJavaIdentifierPart(sql.charAt(end))
                                || sql.charAt(end) == '_')) {
                    end++;
                }
                String name = sql.substring(start, end);
                Guards.rejectIf(
                        params == null || !params.containsKey(name),
                        () -> "Missing named SQL parameter: " + name);
                Object value = params.get(name);
                if (value instanceof Collection<?> col) {
                    if (col.isEmpty()) {
                        out.append("NULL");
                    } else {
                        int k = 0;
                        for (Object item : col) {
                            if (k++ > 0) out.append(',');
                            out.append('?');
                            args.add(item);
                        }
                    }
                } else {
                    out.append('?');
                    args.add(value);
                }
                i = end - 1;
            } else {
                out.append(c);
            }
        }
        return new ParsedNamedSql(out.toString(), args.toArray());
    }

    private static DataAccessException translate(SQLException ex) {
        String state = ex.getSQLState();
        if ("23505".equals(state)) {
            return new DuplicateKeyException(ex.getMessage(), ex);
        }
        if (state != null && state.startsWith("23"))
            return new DataIntegrityViolationException(ex.getMessage(), ex);
        if ("57014".equals(state)) {
            return new QueryTimeoutException(ex.getMessage(), ex);
        }
        if ("40001".equals(state) || "40P01".equals(state) || "55P03".equals(state)) {
            return new TransientDataAccessResourceException(ex.getMessage(), ex);
        }
        return new UncategorizedDataAccessException(ex.getMessage(), ex) {};
    }
}
