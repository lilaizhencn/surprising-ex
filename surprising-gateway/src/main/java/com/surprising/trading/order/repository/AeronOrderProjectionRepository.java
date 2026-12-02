package com.surprising.trading.order.repository;

import com.surprising.aeron.protocol.CoreStateQueryCodec;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.MarginMode;
import com.surprising.trading.api.model.OrderResponse;
import com.surprising.trading.api.model.OrderSide;
import com.surprising.trading.api.model.OrderStatus;
import com.surprising.trading.api.model.OrderType;
import com.surprising.trading.api.model.PositionSide;
import com.surprising.trading.api.model.TimeInForce;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import com.surprising.trading.api.model.OrderCommandReceipt;
import com.surprising.trading.api.model.OrderSubmissionResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.jpa.JpaSqlOperations.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

@Repository
public class AeronOrderProjectionRepository {

    public static final int DEFAULT_MAX_ENCODED_RESPONSE_BYTES = 1_048_576;
    public static final int MAX_ENCODED_RESPONSE_BYTES = 4 * 1_048_576;
    private static final String CURSOR_PREFIX = "order:v1:";

    private final JpaSqlOperations jdbcTemplate;
    private final ProjectionWatermarkWaiter watermarkWaiter;
    private final ObjectMapper objectMapper;
    private final int maxEncodedResponseBytes;

    @Autowired
    public AeronOrderProjectionRepository(
            JpaSqlOperations jdbcTemplate,
            ProjectionWatermarkWaiter watermarkWaiter,
            ObjectMapper objectMapper,
            @Value("${surprising.trading.order.projection.max-encoded-bytes:1048576}")
            int maxEncodedResponseBytes) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.watermarkWaiter = Objects.requireNonNull(watermarkWaiter, "watermarkWaiter");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.maxEncodedResponseBytes = validateMaxEncodedResponseBytes(maxEncodedResponseBytes);
    }

    public AeronOrderProjectionRepository(JpaSqlOperations jdbcTemplate) {
        this(jdbcTemplate, new ProjectionWatermarkWaiter(jdbcTemplate),
                com.surprising.gateway.provider.support.JsonMappers.DEFAULT, DEFAULT_MAX_ENCODED_RESPONSE_BYTES);
    }

    public AeronOrderProjectionRepository(JpaSqlOperations jdbcTemplate, int maxEncodedResponseBytes) {
        this(jdbcTemplate, new ProjectionWatermarkWaiter(jdbcTemplate),
                com.surprising.gateway.provider.support.JsonMappers.DEFAULT, maxEncodedResponseBytes);
    }

    public AeronOrderProjectionRepository(JpaSqlOperations jdbcTemplate,
                                          ProjectionWatermarkWaiter watermarkWaiter) {
        this(jdbcTemplate, watermarkWaiter, com.surprising.gateway.provider.support.JsonMappers.DEFAULT,
                DEFAULT_MAX_ENCODED_RESPONSE_BYTES);
    }

    public AeronOrderProjectionRepository(JpaSqlOperations jdbcTemplate,
                                          ProjectionWatermarkWaiter watermarkWaiter,
                                          int maxEncodedResponseBytes) {
        this(jdbcTemplate, watermarkWaiter, com.surprising.gateway.provider.support.JsonMappers.DEFAULT,
                maxEncodedResponseBytes);
    }

    public ProjectionReadResult byOrder(ProductLine productLine, Long userId, long orderId,
                                        Long minExportSequence) {
        if (userId != null) requireUserId(userId);
        requirePositive(orderId, "orderId");
        return execute(productLine, minExportSequence, Query.byOrder(userId, orderId));
    }

    public OrderCommandReceipt commandResult(ProductLine product, long userId, UUID commandId) {
        var result = submittedCommand(product, userId, commandId);
        return commandReceipt(product, commandId, result, List.of());
    }

    public OrderCommandReceipt algoSubmission(ProductLine product, long userId, UUID commandId) {
        var result = submittedCommand(product, userId, commandId);
        if (result != null && !"UPSERT_ALGO_ORDER".equals(result.commandType()))
            throw new IllegalStateException("algo creation command type mismatch");
        return commandReceipt(product, commandId, result, List.of());
    }

    public OrderCommandReceipt cancellation(ProductLine product, long userId, long orderId, UUID commandId) {
        requirePositive(orderId, "orderId");
        var result = submittedCommand(product, userId, commandId);
        if (result != null && !"CANCEL_ORDER".equals(result.commandType()))
            throw new IllegalStateException("cancellation command identity does not match");
        return commandReceipt(product, commandId, result, List.of(orderId));
    }

    public OrderCommandReceipt cancellationBatch(ProductLine product, long userId, UUID commandId) {
        var result = submittedCommand(product, userId, commandId);
        if (result == null) return commandReceipt(product, commandId, null, List.of());
        if (!"CANCEL_ORDER_BATCH".equals(result.commandType())) throw new IllegalStateException("cancellation batch type mismatch");
        String raw = jdbcTemplate.queryForObject("SELECT cancel_batch_results::text FROM trading_command_results WHERE product_line=? AND user_id=? AND command_id=?",
                String.class, product.name(), userId, commandId);
        // A pre-upgrade receipt needs committed replay enrichment, not Core fallback.
        if (raw == null) return commandReceipt(product, commandId, null, List.of());
        try {
            var facts = objectMapper.readValue(raw, CancelBatchFact[].class);
            if (facts.length == 0 || facts.length > 50) throw new IllegalStateException("invalid cancellation batch size");
            var ids = new ArrayList<Long>();
            var items = new ArrayList<com.surprising.trading.api.model.OrderBatchItemResponse>();
            for (int i = 0; i < facts.length; i++) {
                var fact = facts[i];
                if (fact == null || fact.index() != i || fact.orderId() <= 0 || fact.code() == null || fact.code().isBlank()
                        || com.surprising.aeron.protocol.CoreResultCode.valueOf(fact.code()) == com.surprising.aeron.protocol.CoreResultCode.MATCHING_PENDING
                        || fact.success() != (com.surprising.aeron.protocol.CoreResultCode.valueOf(fact.code()) == com.surprising.aeron.protocol.CoreResultCode.NONE))
                    throw new IllegalStateException("invalid cancellation batch item");
                ids.add(fact.orderId());
                items.add(new com.surprising.trading.api.model.OrderBatchItemResponse(i, fact.success(), fact.code(), null));
            }
            int completed = (int) items.stream().filter(com.surprising.trading.api.model.OrderBatchItemResponse::success).count();
            return new OrderCommandReceipt(commandId, "TERMINAL", result.code(), "committed cancellation batch",
                    OrderCommandReceipt.commandResultUrl(commandId) + "?productLine=" + product.name(), ids,
                    new com.surprising.trading.api.model.OrderBatchResponse(items.size(), completed, items.size()-completed, items), null);
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException ex) {
            throw new org.springframework.dao.DataRetrievalFailureException("invalid cancellation batch projection", ex);
        }
    }

    private record CancelBatchFact(int index, long orderId, boolean success, String code) {}

    public OrderCommandReceipt amendment(ProductLine product, long userId, UUID commandId) {
        var result = submittedCommand(product, userId, commandId);
        if (result != null && !"AMEND_ORDER".equals(result.commandType()))
            throw new IllegalStateException("amendment command identity does not match");
        return commandReceipt(product, commandId, result, List.of());
    }

    private OrderCommandReceipt commandReceipt(ProductLine product, UUID commandId, SubmittedCommand result,
                                                List<Long> orderIds) {
        return new OrderCommandReceipt(commandId, result == null ? "RESULT_UNKNOWN" : "TERMINAL",
                result == null ? "RESULT_UNKNOWN" : result.code(),
                result == null ? "committed command result is not available yet" : "committed command result",
                OrderCommandReceipt.commandResultUrl(commandId) + "?productLine=" + product.name(), orderIds, null, null);
    }

    public OrderSubmissionResponse submission(ProductLine product, long userId, String clientOrderId, UUID commandId) {
        var result = submittedCommand(product, userId, commandId);
        if (result != null && (!"PLACE_ORDER".equals(result.commandType())
                || !Objects.equals(clientOrderId, result.clientOrderId())))
            throw new IllegalStateException("submitted command identity does not match");
        return new OrderSubmissionResponse(userId, product, clientOrderId,
                result == null ? null : result.instrumentId(), commandId,
                result == null ? "RESULT_UNKNOWN" : "TERMINAL", result == null ? "RESULT_UNKNOWN" : result.code());
    }

    private SubmittedCommand submittedCommand(ProductLine product, long userId, UUID commandId) {
        requireProductLine(product);
        requireUserId(userId);
        Objects.requireNonNull(commandId, "commandId");
        var results = jdbcTemplate.query("""
                SELECT command_type,client_order_id,instrument_id,command_status,result_code
                  FROM trading_command_results WHERE product_line=? AND user_id=? AND command_id=?
                """, (r, row) -> {
            try {
                var status = com.surprising.aeron.protocol.ResponseStatus.valueOf(r.getString("command_status"));
                var code = com.surprising.aeron.protocol.CoreResultCode.valueOf(r.getString("result_code"));
                if ((status != com.surprising.aeron.protocol.ResponseStatus.APPLIED
                        && status != com.surprising.aeron.protocol.ResponseStatus.REJECTED)
                        || code == com.surprising.aeron.protocol.CoreResultCode.MATCHING_PENDING)
                    throw new IllegalStateException("command result projection is not terminal");
                return new SubmittedCommand(r.getString("command_type"), r.getString("client_order_id"),
                        r.getString("instrument_id"), code.name());
            } catch (IllegalArgumentException corruptResult) {
                throw new org.springframework.dao.DataRetrievalFailureException("invalid committed command result", corruptResult);
            }
        }, product.name(), userId, commandId);
        return results.isEmpty() ? null : results.getFirst();
    }

    private record SubmittedCommand(String commandType, String clientOrderId, String instrumentId, String code) { }

    public ProjectionReadResult byClientOrderId(ProductLine productLine, long userId,
                                                String clientOrderId, Long minExportSequence) {
        requireUserId(userId);
        if (clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalArgumentException("clientOrderId is required");
        }
        return execute(productLine, minExportSequence,
                Query.byClient(userId, clientOrderId.trim()));
    }

    public ProjectionReadResult openOrders(ProductLine productLine, Long userId, String instrumentId,
                                           String cursor, int limit, Long minExportSequence) {
        if (userId != null) requireUserId(userId);
        requireLimit(limit);
        return execute(productLine, minExportSequence,
                Query.open(userId, instrumentId, decodeCursor(cursor), limit));
    }

    public ProjectionReadResult historyOrders(ProductLine productLine, long userId, String instrumentId,
                                              int limit, Long minimumOrderId, Long startTimeMillis,
                                              Long endTimeMillis, String cursor, Long minExportSequence, OrderStatus status) {
        requireUserId(userId);
        if (status != null && !java.util.Set.of(OrderStatus.FILLED, OrderStatus.CANCELED, OrderStatus.REJECTED).contains(status))
            throw new IllegalArgumentException("history status must be terminal");
        requireLimit(limit);
        if (minimumOrderId != null) requirePositive(minimumOrderId, "orderId");
        if (startTimeMillis != null && startTimeMillis < 0) {
            throw new IllegalArgumentException("startTime must be non-negative");
        }
        if (endTimeMillis != null && endTimeMillis < 0) {
            throw new IllegalArgumentException("endTime must be non-negative");
        }
        if (startTimeMillis != null && endTimeMillis != null && startTimeMillis > endTimeMillis) {
            throw new IllegalArgumentException("startTime must not be after endTime");
        }
        return execute(productLine, minExportSequence,
                Query.history(userId, instrumentId, minimumOrderId, startTimeMillis, endTimeMillis,
                        decodeCursor(cursor), limit, status));
    }

    public ProjectionReadResult search(ProductLine productLine, Long userId, String instrumentId,
                                       OrderStatus status, Long orderId, String cursor,
                                       boolean ascending, int limit, Long minExportSequence) {
        if (userId != null) requireUserId(userId);
        if (orderId != null) requirePositive(orderId, "orderId");
        requireLimit(limit);
        return execute(productLine, minExportSequence,
                Query.search(userId, instrumentId, status, orderId, decodeCursor(cursor), ascending, limit));
    }

    private ProjectionReadResult execute(ProductLine productLine, Long minExportSequence, Query query) {
        requireProductLine(productLine);
        long required = minExportSequence == null ? 0L : minExportSequence;
        if (required < 0L) {
            throw new IllegalArgumentException("minExportSequence must not be negative");
        }
        ProjectionReadResult readiness = minExportSequence == null
                ? ProjectionReadResult.ok(List.of(), null, false, 0L, 0L)
                : watermarkWaiter.await(productLine, required,
                ProjectionWatermarkWaiter.DEFAULT_MAX_WAIT_MS);
        if (!readiness.ready()) return readiness;

        List<Object> arguments = new ArrayList<>(query.arguments());
        arguments.set(0, productLine.name());
        List<ProjectionRow> candidates = jdbcTemplate.query(query.sql(), rowMapper(), arguments.toArray());
        List<OrderResponse> orders = new ArrayList<>(Math.min(candidates.size(), query.limit()));
        Cursor lastCursor = null;
        int encodedBytes = 2;
        boolean hasMore = false;
        for (int index = 0; index < candidates.size(); index++) {
            ProjectionRow candidate = candidates.get(index);
            int itemBytes = encodedBytes(candidate.order());
            int nextBytes = orders.isEmpty() ? 2 + itemBytes : encodedBytes + 1 + itemBytes;
            if (nextBytes > maxEncodedResponseBytes && !orders.isEmpty()) {
                hasMore = true;
                break;
            }
            if (nextBytes > maxEncodedResponseBytes) {
                return ProjectionReadResult.responseTooLarge(readiness.observedExportSequence(), required,
                        encodeCursor(candidate.cursor().updatedAtEpochMillis(), candidate.cursor().orderId()));
            }
            orders.add(candidate.order());
            encodedBytes = nextBytes;
            lastCursor = candidate.cursor();
            if (orders.size() == query.limit()) {
                hasMore = candidates.size() > index + 1;
                break;
            }
        }
        String nextCursor = hasMore && lastCursor != null
                ? encodeCursor(lastCursor.updatedAtEpochMillis(), lastCursor.orderId())
                : null;
        return ProjectionReadResult.ok(orders, nextCursor, hasMore,
                readiness.observedExportSequence(), required, encodedBytes);
    }

    private RowMapper<ProjectionRow> rowMapper() {
        return (result, rowNum) -> {
            byte[] raw = result.getBytes("raw_order_state");
            return new ProjectionRow(map(raw),
                    new Cursor(result.getLong("updated_at_epoch_ms"), result.getLong("order_id")));
        };
    }

    private int encodedBytes(OrderResponse order) {
        try {
            return objectMapper.writeValueAsBytes(order).length;
        } catch (Exception exception) {
            throw new IllegalStateException("failed to encode projected order response", exception);
        }
    }

    public static String encodeCursor(long updatedAtEpochMillis, long orderId) {
        if (updatedAtEpochMillis < 0L || orderId <= 0L) {
            throw new IllegalArgumentException("invalid order cursor");
        }
        String value = CURSOR_PREFIX + updatedAtEpochMillis + ':' + orderId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    public static Cursor decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!decoded.startsWith(CURSOR_PREFIX)) throw new IllegalArgumentException("invalid order cursor");
            String[] parts = decoded.substring(CURSOR_PREFIX.length()).split(":", -1);
            if (parts.length != 2) throw new IllegalArgumentException("invalid order cursor");
            return new Cursor(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("invalid order cursor", exception);
        }
    }

    private static OrderResponse map(byte[] raw) {
        var view = CoreStateQueryCodec.decodeOrderState(raw);
        OrderStatus status = "OPEN".equals(view.status())
                ? (view.executedQuantitySteps() == 0 ? OrderStatus.ACCEPTED : OrderStatus.PARTIALLY_FILLED)
                : OrderStatus.valueOf(view.status());
        return new OrderResponse(view.orderId(), view.userId(), emptyToNull(view.clientOrderId()), view.instrumentId(),
                OrderSide.valueOf(view.side().name()), OrderType.valueOf(view.orderType().name()),
                TimeInForce.valueOf(view.timeInForce().name()), view.priceTicks(), view.quantitySteps(),
                view.executedQuantitySteps(), view.remainingQuantitySteps(), MarginMode.valueOf(view.marginMode().name()),
                PositionSide.valueOf(view.positionSide().name()), view.makerFeeRatePpm(), view.takerFeeRatePpm(),
                view.reduceOnly(), view.postOnly(), status, null,
                Instant.ofEpochMilli(view.createdAtEpochMillis()), Instant.ofEpochMilli(view.updatedAtEpochMillis()),
                view.cumulativeFeeUnits(), view.getExecutedValueTicks(), view.getAveragePriceTicks());
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static int validateMaxEncodedResponseBytes(int value) {
        if (value < 1 || value > MAX_ENCODED_RESPONSE_BYTES) {
            throw new IllegalArgumentException("maxEncodedResponseBytes must be in [1,4MiB]");
        }
        return value;
    }

    private static void requireProductLine(ProductLine productLine) {
        if (productLine == null) throw new IllegalArgumentException("productLine is required");
    }

    private static void requireUserId(long userId) {
        if (userId <= 0L) throw new IllegalArgumentException("userId must be positive");
    }

    private static void requirePositive(long value, String field) {
        if (value <= 0L) throw new IllegalArgumentException(field + " must be positive");
    }

    private static void requireLimit(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("limit must be in [1, 1000]");
    }

    public record Cursor(long updatedAtEpochMillis, long orderId) {
        public Cursor {
            if (updatedAtEpochMillis < 0L || orderId <= 0L) throw new IllegalArgumentException("invalid order cursor");
        }
    }

    private record ProjectionRow(OrderResponse order, Cursor cursor) {
    }

    private record Query(String sql, List<Object> arguments, int limit) {
        private static Query byOrder(Long userId, long orderId) {
            return new Query(base(userId) + " AND order_id = ? LIMIT 1", args(userId, orderId), 1);
        }

        private static Query byClient(Long userId, String clientOrderId) {
            return new Query(base(userId) + " AND client_order_id = ? LIMIT 1",
                    args(userId, clientOrderId), 1);
        }

        private static Query open(Long userId, String instrumentId, Cursor cursor, int limit) {
            StringBuilder sql = new StringBuilder(base(userId)).append(" AND status = 'OPEN'");
            List<Object> arguments = new ArrayList<>(args(userId));
            appendSymbol(sql, arguments, instrumentId);
            appendCursor(sql, arguments, cursor, false);
            sql.append(" ORDER BY updated_at_epoch_ms DESC, order_id DESC LIMIT ?");
            arguments.add(limit + 1);
            return new Query(sql.toString(), arguments, limit);
        }

        private static Query history(Long userId, String instrumentId, Long minimumOrderId,
                                     Long startTimeMillis, Long endTimeMillis, Cursor cursor, int limit, OrderStatus status) {
            StringBuilder sql = new StringBuilder(base(userId)).append(" AND status <> 'OPEN'");
            List<Object> arguments = new ArrayList<>(args(userId));
            appendSymbol(sql, arguments, instrumentId);
            if (status != null) append(sql, arguments, " AND status = ?", status.name());
            append(sql, arguments, " AND order_id >= ?", minimumOrderId);
            append(sql, arguments, " AND created_at_epoch_ms >= ?", startTimeMillis);
            append(sql, arguments, " AND created_at_epoch_ms <= ?", endTimeMillis);
            appendCursor(sql, arguments, cursor, false);
            sql.append(" ORDER BY updated_at_epoch_ms DESC, order_id DESC LIMIT ?");
            arguments.add(limit + 1);
            return new Query(sql.toString(), arguments, limit);
        }

        private static Query search(Long userId, String instrumentId, OrderStatus status, Long orderId,
                                    Cursor cursor, boolean ascending, int limit) {
            StringBuilder sql = new StringBuilder(base(userId));
            List<Object> arguments = new ArrayList<>(args(userId));
            appendSymbol(sql, arguments, instrumentId);
            if (status != null) append(sql, arguments, " AND status = ?", coreStatus(status));
            append(sql, arguments, " AND order_id = ?", orderId);
            appendCursor(sql, arguments, cursor, ascending);
            sql.append(" ORDER BY updated_at_epoch_ms ").append(ascending ? "ASC" : "DESC")
                    .append(", order_id ").append(ascending ? "ASC" : "DESC").append(" LIMIT ?");
            arguments.add(limit + 1);
            return new Query(sql.toString(), arguments, limit);
        }

        private static String base(Long userId) {
            StringBuilder sql = new StringBuilder("SELECT order_id, updated_at_epoch_ms, raw_order_state "
                    + "FROM trading_orders WHERE product_line = ?");
            return userId == null ? sql.toString() : sql + " AND user_id = ?";
        }

        private static List<Object> args(Long userId, Object... values) {
            List<Object> arguments = new ArrayList<>();
            arguments.add(null);
            if (userId != null) arguments.add(userId);
            arguments.addAll(List.of(values));
            return arguments;
        }

        private static void appendSymbol(StringBuilder sql, List<Object> arguments, String instrumentId) {
            append(sql, arguments, " AND instrument_id = ?", instrumentId == null || instrumentId.isBlank() ? null : instrumentId);
        }

        private static void append(StringBuilder sql, List<Object> arguments, String clause, Object value) {
            if (value != null) {
                sql.append(clause);
                arguments.add(value);
            }
        }

        private static void appendCursor(StringBuilder sql, List<Object> arguments, Cursor cursor,
                                         boolean ascending) {
            if (cursor == null) return;
            String operator = ascending ? ">" : "<";
            sql.append(" AND (updated_at_epoch_ms ").append(operator)
                    .append(" ? OR (updated_at_epoch_ms = ? AND order_id ").append(operator).append(" ?))");
            arguments.add(cursor.updatedAtEpochMillis());
            arguments.add(cursor.updatedAtEpochMillis());
            arguments.add(cursor.orderId());
        }

        private static String coreStatus(OrderStatus status) {
            return switch (status) {
                case ACCEPTED, PARTIALLY_FILLED -> "OPEN";
                default -> status.name();
            };
        }
    }
}
