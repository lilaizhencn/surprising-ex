package com.surprising.trading.order.repository;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus;
import com.surprising.gateway.provider.support.JsonMappers;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.jpa.JpaSqlOperations.RowMapper;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Repository
public class AeronOrderProjectionRepository {
    public static final int DEFAULT_MAX_ENCODED_RESPONSE_BYTES = 1_048_576;
    public static final int MAX_ENCODED_RESPONSE_BYTES = 4 * 1_048_576;
    private static final String CURSOR_PREFIX = "order:v1:";
    private static final Set<OrderStatus> TERMINAL_STATUSES =
            Set.of(OrderStatus.FILLED, OrderStatus.CANCELED, OrderStatus.REJECTED);
    private static final RowMapper<ProjectionRow> ROW_MAPPER =
            (rs, rowNum) ->
                    new ProjectionRow(
                            map(rs.getBytes("raw_order_state")),
                            new Cursor(rs.getLong("updated_at_epoch_ms"), rs.getLong("order_id")));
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
        Guards.rejectIf(
                maxEncodedResponseBytes < 1 || maxEncodedResponseBytes > MAX_ENCODED_RESPONSE_BYTES,
                "maxEncodedResponseBytes must be in [1,4MiB]");
        this.maxEncodedResponseBytes = maxEncodedResponseBytes;
    }

    public AeronOrderProjectionRepository(JpaSqlOperations jdbcTemplate) {
        this(
                jdbcTemplate,
                new ProjectionWatermarkWaiter(jdbcTemplate),
                JsonMappers.DEFAULT,
                DEFAULT_MAX_ENCODED_RESPONSE_BYTES);
    }

    public AeronOrderProjectionRepository(
            JpaSqlOperations jdbcTemplate, int maxEncodedResponseBytes) {
        this(
                jdbcTemplate,
                new ProjectionWatermarkWaiter(jdbcTemplate),
                JsonMappers.DEFAULT,
                maxEncodedResponseBytes);
    }

    public AeronOrderProjectionRepository(
            JpaSqlOperations jdbcTemplate, ProjectionWatermarkWaiter watermarkWaiter) {
        this(
                jdbcTemplate,
                watermarkWaiter,
                JsonMappers.DEFAULT,
                DEFAULT_MAX_ENCODED_RESPONSE_BYTES);
    }

    public AeronOrderProjectionRepository(
            JpaSqlOperations jdbcTemplate,
            ProjectionWatermarkWaiter watermarkWaiter,
            int maxEncodedResponseBytes) {
        this(jdbcTemplate, watermarkWaiter, JsonMappers.DEFAULT, maxEncodedResponseBytes);
    }

    public ProjectionReadResult byOrder(
            ProductLine productLine, Long userId, long orderId, Long minExportSequence) {
        if (userId != null) requirePositive(userId, "userId");
        requirePositive(orderId, "orderId");
        return execute(productLine, minExportSequence, Query.byOrder(userId, orderId));
    }

    public OrderCommandReceipt commandResult(ProductLine product, long userId, UUID commandId) {
        return commandReceipt(
                product, commandId, submittedCommand(product, userId, commandId), List.of());
    }

    public OrderCommandReceipt algoSubmission(ProductLine product, long userId, UUID commandId) {
        return typedReceipt(
                product,
                userId,
                commandId,
                "UPSERT_ALGO_ORDER",
                "algo creation command type mismatch",
                List.of());
    }

    public OrderCommandReceipt cancellation(
            ProductLine product, long userId, long orderId, UUID commandId) {
        requirePositive(orderId, "orderId");
        return typedReceipt(
                product,
                userId,
                commandId,
                "CANCEL_ORDER",
                "cancellation command identity does not match",
                List.of(orderId));
    }

    public OrderCommandReceipt amendment(ProductLine product, long userId, UUID commandId) {
        return typedReceipt(
                product,
                userId,
                commandId,
                "AMEND_ORDER",
                "amendment command identity does not match",
                List.of());
    }

    private OrderCommandReceipt typedReceipt(
            ProductLine product,
            long userId,
            UUID commandId,
            String expectedType,
            String errorMsg,
            List<Long> orderIds) {
        var result = submittedCommand(product, userId, commandId);
        Guards.rejectStateIf(
                result != null && !expectedType.equals(result.commandType()), errorMsg);
        return commandReceipt(product, commandId, result, orderIds);
    }

    public OrderCommandReceipt cancellationBatch(ProductLine product, long userId, UUID commandId) {
        var result = submittedCommand(product, userId, commandId);
        if (result == null) return commandReceipt(product, commandId, null, List.of());
        Guards.rejectStateIf(
                !"CANCEL_ORDER_BATCH".equals(result.commandType()),
                "cancellation batch type mismatch");
        String raw =
                jdbcTemplate.queryForObject(
                        "SELECT cancel_batch_results::text FROM trading_command_results WHERE"
                                + " product_line=? AND user_id=? AND command_id=?",
                        String.class,
                        product,
                        userId,
                        commandId);
        if (raw == null) return commandReceipt(product, commandId, null, List.of());
        try {
            var facts = objectMapper.readValue(raw, CancelBatchFact[].class);
            Guards.rejectStateIf(
                    facts.length == 0 || facts.length > 50, "invalid cancellation batch size");
            var ids = new ArrayList<Long>(facts.length);
            var items = new ArrayList<OrderBatchItemResponse>(facts.length);
            int completed = 0;
            for (int i = 0; i < facts.length; i++) {
                var fact = facts[i];
                if (fact == null
                        || fact.index() != i
                        || fact.orderId() <= 0
                        || Guards.isBlank(fact.code())
                        || CoreResultCode.valueOf(fact.code()) == CoreResultCode.MATCHING_PENDING
                        || fact.success()
                                != (CoreResultCode.valueOf(fact.code()) == CoreResultCode.NONE))
                    throw new IllegalStateException("invalid cancellation batch item");
                ids.add(fact.orderId());
                if (fact.success()) completed++;
                items.add(new OrderBatchItemResponse(i, fact.success(), fact.code(), null));
            }
            return new OrderCommandReceipt(
                    commandId,
                    "TERMINAL",
                    result.code(),
                    "committed cancellation batch",
                    OrderCommandReceipt.commandResultUrl(commandId)
                            + "?productLine="
                            + product.name(),
                    ids,
                    new OrderBatchResponse(
                            items.size(), completed, items.size() - completed, items),
                    null);
        } catch (IllegalArgumentException | JacksonException ex) {
            throw new DataRetrievalFailureException("invalid cancellation batch projection", ex);
        }
    }

    private record CancelBatchFact(int index, long orderId, boolean success, String code) {}

    private record SubmittedCommand(
            String commandType, String clientOrderId, String instrumentId, String code) {}

    private OrderCommandReceipt commandReceipt(
            ProductLine product, UUID commandId, SubmittedCommand result, List<Long> orderIds) {
        return new OrderCommandReceipt(
                commandId,
                result == null ? "RESULT_UNKNOWN" : "TERMINAL",
                result == null ? "RESULT_UNKNOWN" : result.code(),
                result == null
                        ? "committed command result is not available yet"
                        : "committed command result",
                OrderCommandReceipt.commandResultUrl(commandId) + "?productLine=" + product.name(),
                orderIds,
                null,
                null);
    }

    public OrderSubmissionResponse submission(
            ProductLine product, long userId, String clientOrderId, UUID commandId) {
        var result = submittedCommand(product, userId, commandId);
        Guards.rejectStateIf(
                result != null
                        && (!"PLACE_ORDER".equals(result.commandType())
                                || !Objects.equals(clientOrderId, result.clientOrderId())),
                "submitted command identity does not match");
        return new OrderSubmissionResponse(
                userId,
                product,
                clientOrderId,
                result == null ? null : result.instrumentId(),
                commandId,
                result == null ? "RESULT_UNKNOWN" : "TERMINAL",
                result == null ? "RESULT_UNKNOWN" : result.code());
    }

    private SubmittedCommand submittedCommand(ProductLine product, long userId, UUID commandId) {
        Guards.requireNonNull(product, "productLine is required");
        requirePositive(userId, "userId");
        Objects.requireNonNull(commandId, "commandId");
        return jdbcTemplate
                .queryOptional(
                        "SELECT"
                            + " command_type,client_order_id,instrument_id,command_status,result_code"
                            + " FROM trading_command_results WHERE product_line=? AND user_id=? AND"
                            + " command_id=?",
                        (r, row) -> {
                            try {
                                var status = ResponseStatus.valueOf(r.getString("command_status"));
                                var code = CoreResultCode.valueOf(r.getString("result_code"));
                                Guards.rejectStateIf(
                                        (status != ResponseStatus.APPLIED
                                                        && status != ResponseStatus.REJECTED)
                                                || code == CoreResultCode.MATCHING_PENDING,
                                        "command result projection is not terminal");
                                return new SubmittedCommand(
                                        r.getString("command_type"),
                                        r.getString("client_order_id"),
                                        r.getString("instrument_id"),
                                        code.name());
                            } catch (IllegalArgumentException ex) {
                                throw new DataRetrievalFailureException(
                                        "invalid committed command result", ex);
                            }
                        },
                        product,
                        userId,
                        commandId)
                .orElse(null);
    }

    public ProjectionReadResult byClientOrderId(
            ProductLine productLine, long userId, String clientOrderId, Long minExportSequence) {
        requirePositive(userId, "userId");
        Guards.requireNonBlank(clientOrderId, "clientOrderId is required");
        return execute(
                productLine, minExportSequence, Query.byClient(userId, clientOrderId.trim()));
    }

    public ProjectionReadResult openOrders(
            ProductLine productLine,
            Long userId,
            String instrumentId,
            String cursor,
            int limit,
            Long minExportSequence) {
        if (userId != null) requirePositive(userId, "userId");
        requireLimit(limit);
        return execute(
                productLine,
                minExportSequence,
                Query.open(userId, instrumentId, decodeCursor(cursor), limit));
    }

    public ProjectionReadResult historyOrders(
            ProductLine productLine,
            long userId,
            String instrumentId,
            int limit,
            Long minimumOrderId,
            Long startTimeMillis,
            Long endTimeMillis,
            String cursor,
            Long minExportSequence,
            OrderStatus status) {
        requirePositive(userId, "userId");
        Guards.rejectIf(
                status != null && !TERMINAL_STATUSES.contains(status),
                "history status must be terminal");
        requireLimit(limit);
        if (minimumOrderId != null) requirePositive(minimumOrderId, "orderId");
        Guards.rejectIf(
                startTimeMillis != null && startTimeMillis < 0, "startTime must be non-negative");
        Guards.rejectIf(endTimeMillis != null && endTimeMillis < 0, "endTime must be non-negative");
        Guards.rejectIf(
                startTimeMillis != null && endTimeMillis != null && startTimeMillis > endTimeMillis,
                "startTime must not be after endTime");
        return execute(
                productLine,
                minExportSequence,
                Query.history(
                        userId,
                        instrumentId,
                        minimumOrderId,
                        startTimeMillis,
                        endTimeMillis,
                        decodeCursor(cursor),
                        limit,
                        status));
    }

    public ProjectionReadResult search(
            ProductLine productLine,
            Long userId,
            String instrumentId,
            OrderStatus status,
            Long orderId,
            String cursor,
            boolean ascending,
            int limit,
            Long minExportSequence) {
        if (userId != null) requirePositive(userId, "userId");
        if (orderId != null) requirePositive(orderId, "orderId");
        requireLimit(limit);
        return execute(
                productLine,
                minExportSequence,
                Query.search(
                        userId,
                        instrumentId,
                        status,
                        orderId,
                        decodeCursor(cursor),
                        ascending,
                        limit));
    }

    private ProjectionReadResult execute(
            ProductLine productLine, Long minExportSequence, Query query) {
        Guards.requireNonNull(productLine, "productLine is required");
        long required = Guards.orElse(minExportSequence, 0L);
        Guards.rejectIf(required < 0L, "minExportSequence must not be negative");
        ProjectionReadResult readiness =
                minExportSequence == null
                        ? ProjectionReadResult.ok(List.of(), null, false, 0L, 0L)
                        : watermarkWaiter.await(
                                productLine,
                                required,
                                ProjectionWatermarkWaiter.DEFAULT_MAX_WAIT_MS);
        if (!readiness.ready()) return readiness;
        List<Object> arguments = new ArrayList<>(query.arguments());
        arguments.set(0, productLine.name());
        List<ProjectionRow> candidates =
                jdbcTemplate.query(query.sql(), ROW_MAPPER, arguments.toArray());
        List<OrderResponse> orders = new ArrayList<>(Math.min(candidates.size(), query.limit()));
        Cursor lastCursor = null;
        int encodedBytes = 2;
        boolean hasMore = false;
        for (int index = 0; index < candidates.size(); index++) {
            ProjectionRow candidate = candidates.get(index);
            int itemBytes = encodedBytes(candidate.order());
            int nextBytes = orders.isEmpty() ? 2 + itemBytes : encodedBytes + 1 + itemBytes;
            if (nextBytes > maxEncodedResponseBytes) {
                if (!orders.isEmpty()) {
                    hasMore = true;
                    break;
                }
                return ProjectionReadResult.responseTooLarge(
                        readiness.observedExportSequence(),
                        required,
                        encodeCursor(
                                candidate.cursor().updatedAtEpochMillis(),
                                candidate.cursor().orderId()));
            }
            orders.add(candidate.order());
            encodedBytes = nextBytes;
            lastCursor = candidate.cursor();
            if (orders.size() == query.limit()) {
                hasMore = candidates.size() > index + 1;
                break;
            }
        }
        String nextCursor =
                hasMore && lastCursor != null
                        ? encodeCursor(lastCursor.updatedAtEpochMillis(), lastCursor.orderId())
                        : null;
        return ProjectionReadResult.ok(
                orders,
                nextCursor,
                hasMore,
                readiness.observedExportSequence(),
                required,
                encodedBytes);
    }

    private int encodedBytes(OrderResponse order) {
        try {
            return objectMapper.writeValueAsBytes(order).length;
        } catch (Exception ex) {
            throw new IllegalStateException("failed to encode projected order response", ex);
        }
    }

    public static String encodeCursor(long updatedAtEpochMillis, long orderId) {
        Guards.rejectIf(updatedAtEpochMillis < 0L || orderId <= 0L, "invalid order cursor");
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                        (CURSOR_PREFIX + updatedAtEpochMillis + ':' + orderId)
                                .getBytes(StandardCharsets.UTF_8));
    }

    public static Cursor decodeCursor(String cursor) {
        if (Guards.isBlank(cursor)) return null;
        try {
            String decoded =
                    new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            Guards.rejectIf(!decoded.startsWith(CURSOR_PREFIX), "invalid order cursor");
            String[] parts = decoded.substring(CURSOR_PREFIX.length()).split(":", -1);
            Guards.rejectIf(parts.length != 2, "invalid order cursor");
            return new Cursor(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("invalid order cursor", ex);
        }
    }

    private static OrderResponse map(byte[] raw) {
        var view = CoreStateQueryCodec.decodeOrderState(raw);
        OrderStatus status =
                "OPEN".equals(view.status())
                        ? (view.executedQuantitySteps() == 0
                                ? OrderStatus.ACCEPTED
                                : OrderStatus.PARTIALLY_FILLED)
                        : OrderStatus.valueOf(view.status());
        String clientOrderId = view.clientOrderId();
        return new OrderResponse(
                view.orderId(),
                view.userId(),
                Guards.isEmpty(clientOrderId) ? null : clientOrderId,
                view.instrumentId(),
                OrderSide.valueOf(view.side().name()),
                OrderType.valueOf(view.orderType().name()),
                TimeInForce.valueOf(view.timeInForce().name()),
                view.priceTicks(),
                view.quantitySteps(),
                view.executedQuantitySteps(),
                view.remainingQuantitySteps(),
                MarginMode.valueOf(view.marginMode().name()),
                PositionSide.valueOf(view.positionSide().name()),
                view.makerFeeRatePpm(),
                view.takerFeeRatePpm(),
                view.reduceOnly(),
                view.postOnly(),
                status,
                null,
                Instant.ofEpochMilli(view.createdAtEpochMillis()),
                Instant.ofEpochMilli(view.updatedAtEpochMillis()),
                view.cumulativeFeeUnits(),
                view.getExecutedValueTicks(),
                view.getAveragePriceTicks());
    }

    private static void requirePositive(long value, String field) {
        Guards.rejectIf(value <= 0L, field + " must be positive");
    }

    private static void requireLimit(int limit) {
        Guards.rejectIf(limit < 1 || limit > 1000, "limit must be in [1, 1000]");
    }

    public record Cursor(long updatedAtEpochMillis, long orderId) {
        public Cursor {
            Guards.rejectIf(updatedAtEpochMillis < 0L || orderId <= 0L, "invalid order cursor");
        }
    }

    private record ProjectionRow(OrderResponse order, Cursor cursor) {}

    private record Query(String sql, List<Object> arguments, int limit) {
        private static Query byOrder(Long userId, long orderId) {
            return new Query(base(userId) + " AND order_id = ? LIMIT 1", args(userId, orderId), 1);
        }

        private static Query byClient(Long userId, String clientOrderId) {
            return new Query(
                    base(userId) + " AND client_order_id = ? LIMIT 1",
                    args(userId, clientOrderId),
                    1);
        }

        private static Query open(Long userId, String instrumentId, Cursor cursor, int limit) {
            var sql = new StringBuilder(base(userId)).append(" AND status = 'OPEN'");
            var arguments = args(userId);
            appendSymbol(sql, arguments, instrumentId);
            return finish(sql, arguments, cursor, false, limit);
        }

        private static Query history(
                Long userId,
                String instrumentId,
                Long minimumOrderId,
                Long startTimeMillis,
                Long endTimeMillis,
                Cursor cursor,
                int limit,
                OrderStatus status) {
            var sql = new StringBuilder(base(userId)).append(" AND status <> 'OPEN'");
            var arguments = args(userId);
            appendSymbol(sql, arguments, instrumentId);
            if (status != null) append(sql, arguments, " AND status = ?", status.name());
            append(sql, arguments, " AND order_id >= ?", minimumOrderId);
            append(sql, arguments, " AND created_at_epoch_ms >= ?", startTimeMillis);
            append(sql, arguments, " AND created_at_epoch_ms <= ?", endTimeMillis);
            return finish(sql, arguments, cursor, false, limit);
        }

        private static Query search(
                Long userId,
                String instrumentId,
                OrderStatus status,
                Long orderId,
                Cursor cursor,
                boolean ascending,
                int limit) {
            var sql = new StringBuilder(base(userId));
            var arguments = args(userId);
            appendSymbol(sql, arguments, instrumentId);
            if (status != null)
                append(
                        sql,
                        arguments,
                        " AND status = ?",
                        status == OrderStatus.ACCEPTED || status == OrderStatus.PARTIALLY_FILLED
                                ? "OPEN"
                                : status.name());
            append(sql, arguments, " AND order_id = ?", orderId);
            return finish(sql, arguments, cursor, ascending, limit);
        }

        private static Query finish(
                StringBuilder sql,
                List<Object> arguments,
                Cursor cursor,
                boolean ascending,
                int limit) {
            if (cursor != null) {
                String op = ascending ? ">" : "<";
                sql.append(" AND (updated_at_epoch_ms ")
                        .append(op)
                        .append(" ? OR (updated_at_epoch_ms = ? AND order_id ")
                        .append(op)
                        .append(" ?))");
                arguments.addAll(
                        List.of(
                                cursor.updatedAtEpochMillis(),
                                cursor.updatedAtEpochMillis(),
                                cursor.orderId()));
            }
            String dir = ascending ? "ASC" : "DESC";
            sql.append(" ORDER BY updated_at_epoch_ms ")
                    .append(dir)
                    .append(", order_id ")
                    .append(dir)
                    .append(" LIMIT ?");
            arguments.add(limit + 1);
            return new Query(sql.toString(), arguments, limit);
        }

        private static String base(Long userId) {
            String base =
                    "SELECT order_id, updated_at_epoch_ms, raw_order_state FROM trading_orders"
                            + " WHERE product_line = ?";
            return userId == null ? base : base + " AND user_id = ?";
        }

        private static List<Object> args(Long userId, Object... values) {
            var arguments = new ArrayList<Object>();
            arguments.add(null);
            if (userId != null) arguments.add(userId);
            arguments.addAll(List.of(values));
            return arguments;
        }

        private static void appendSymbol(
                StringBuilder sql, List<Object> arguments, String instrumentId) {
            append(
                    sql,
                    arguments,
                    " AND instrument_id = ?",
                    Guards.isBlank(instrumentId) ? null : instrumentId);
        }

        private static void append(
                StringBuilder sql, List<Object> arguments, String clause, Object value) {
            if (value != null) {
                sql.append(clause);
                arguments.add(value);
            }
        }
    }
}
