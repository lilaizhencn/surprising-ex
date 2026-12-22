package com.surprising.jdbc;

import com.surprising.trading.api.utils.Guards;
import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;

/** PostgreSQL 时间、枚举和 record 投影转换。部分聚合查询按列顺序映射。 */
public final class JdbcRows {
    private JdbcRows() {}

    public static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    public static String enumName(Enum<?> value) {
        return value == null ? null : value.name();
    }

    public static Object[] parameters(Object[] values) {
        Object[] result = values;
        for (int i = 0; i < values.length; i++) {
            Object value = values[i];
            if (value instanceof Instant || value instanceof Enum<?>) {
                if (result == values) result = values.clone();
                result[i] =
                        value instanceof Instant instant
                                ? timestamp(instant)
                                : ((Enum<?>) value).name();
            }
        }
        return result;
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
}
