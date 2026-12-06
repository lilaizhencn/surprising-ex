package com.surprising.trading.order.service;

import com.surprising.aeron.client.*;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.exception.OrderCommandRejectedException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class OrderAeronGateway {
    private final AeronClientPool clients;

    @Autowired
    public OrderAeronGateway(AeronClientPool clients) {
        this.clients = Objects.requireNonNull(clients, "clients");
    }

    public CoreCommandOutcome commandOutcome(
            CoreMessageType type, UUID commandId, long userId, byte[] payload) {
        return clients.commandOutcome(type, commandId, userId, payload);
    }

    public CompletableFuture<CoreCommandOutcome> commandOutcomeAsync(
            CoreMessageType type, UUID commandId, long userId, byte[] payload) {
        return clients.commandOutcomeAsync(type, commandId, userId, payload);
    }

    public CoreResponse commandResult(UUID commandId) {
        return clients.commandResult(Objects.requireNonNull(commandId, "commandId"), 0L);
    }

    public CoreResponse command(CoreMessageType type, UUID commandId, long userId, byte[] payload) {
        CoreResponse response = clients.command(type, commandId, userId, payload);
        if (response.commandStatus() != ResponseStatus.APPLIED) {
            throw new OrderCommandRejectedException(response.resultCode());
        }
        return response;
    }

    public boolean tryCommand(CoreMessageType type, UUID commandId, long userId, byte[] payload) {
        return clients.command(type, commandId, userId, payload).commandStatus()
                == ResponseStatus.APPLIED;
    }

    public CoreUserStateView userState(long userId) {
        CoreResponse response =
                clients.query(
                        CoreMessageType.USER_STATE_QUERY, UUID.randomUUID(), userId, new byte[0]);
        if (response.status() == ResponseStatus.REJECTED
                && response.resultCode() == CoreResultCode.ENTITY_NOT_FOUND) {
            return null;
        }
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode().name() + ": Aeron user query failed");
        return CoreStateQueryCodec.decodeUserState(response.data());
    }

    public com.surprising.aeron.protocol.CoreMaintenanceCodec.Page maintenance(
            String instrumentId, long afterUserId, int limit) {
        var response =
                clients.query(
                        CoreMessageType.INSTRUMENT_MAINTENANCE_QUERY,
                        UUID.randomUUID(),
                        0,
                        com.surprising.aeron.protocol.CoreMaintenanceCodec.encodeQuery(
                                new com.surprising.aeron.protocol.CoreMaintenanceCodec.Query(
                                        instrumentId, afterUserId, limit)));
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode() + ": maintenance query failed");
        return com.surprising.aeron.protocol.CoreMaintenanceCodec.decodePage(response.data());
    }

    public com.surprising.aeron.protocol.CoreProtocolModels.CoreSettlementProgressView
            settlementProgress(String instrumentId) {
        var response =
                clients.query(
                        CoreMessageType.SETTLEMENT_PROGRESS_QUERY,
                        UUID.randomUUID(),
                        0,
                        CoreStateQueryCodec.encodeSettlementProgressQuery(instrumentId));
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode() + ": settlement query failed");
        return com.surprising.aeron.protocol.CoreSettlementProgressCodec.decode(response.data());
    }

    public CoreOrderStateView orderState(long userId, long orderId) {
        Guards.rejectIf(
                userId < 0 || orderId <= 0,
                "userId must be non-negative and orderId must be positive");
        CoreResponse response =
                clients.query(
                        CoreMessageType.ORDER_STATE_QUERY,
                        UUID.randomUUID(),
                        userId,
                        TradingCommandCodec.encodeOrderStateQuery(orderId));
        if (response.status() == ResponseStatus.REJECTED
                && response.resultCode() == CoreResultCode.ENTITY_NOT_FOUND) {
            return null;
        }
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode().name() + ": Aeron order query failed");
        CoreOrderStateView order = CoreStateQueryCodec.decodeOrderState(response.data());
        return userId == 0 || order.userId() == userId ? order : null;
    }

    public CoreOrderStateView orderStateByClientOrderId(long userId, String clientOrderId) {
        Guards.rejectIf(
                userId <= 0 || Guards.isBlank(clientOrderId),
                "userId and clientOrderId are required");
        CoreResponse response =
                clients.query(
                        CoreMessageType.CLIENT_ORDER_STATE_QUERY,
                        UUID.randomUUID(),
                        userId,
                        CoreStateQueryCodec.encodeClientOrderStateQuery(clientOrderId.trim()));
        if (response.status() == ResponseStatus.REJECTED
                && response.resultCode() == CoreResultCode.ENTITY_NOT_FOUND) {
            return null;
        }
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode().name() + ": Aeron client order query failed");
        return CoreStateQueryCodec.decodeOrderState(response.data());
    }

    public List<CoreOrderStateView> openOrders(
            long userId, String instrumentId, long beforeOrderId, int limit) {
        Guards.rejectIf(
                userId < 0 || beforeOrderId < 0 || limit < 1 || limit > 1_001,
                "invalid open orders query");
        CoreResponse response =
                clients.query(
                        CoreMessageType.USER_OPEN_ORDERS_QUERY,
                        UUID.randomUUID(),
                        userId,
                        CoreStateQueryCodec.encodeOpenOrdersQuery(
                                new CoreOpenOrdersQuery(instrumentId, beforeOrderId, limit)));
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode().name() + ": Aeron open orders query failed");
        return CoreStateQueryCodec.decodeOpenOrders(response.data()).orders();
    }

    public List<CoreOrderStateView> lifecycleOpenOrders(String instrumentId, int limit) {
        Guards.rejectIf(limit < 1 || limit > 1000, "limit must be in [1, 1000]");
        CoreResponse response = clients.lifecycleOpenOrders(0L, instrumentId, limit);
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode().name() + ": Aeron lifecycle order query failed");
        return CoreStateQueryCodec.decodeOpenOrders(response.data()).orders();
    }

    public PreflightResult preflight(
            long userId, com.surprising.aeron.protocol.PlaceOrderCommand command) {
        CoreResponse response =
                clients.query(
                        CoreMessageType.ORDER_PREFLIGHT_QUERY,
                        UUID.randomUUID(),
                        userId,
                        TradingCommandCodec.encodePlaceOrder(command));
        if (response.status() == ResponseStatus.OK) {
            return new PreflightResult(
                    CoreResultCode.NONE,
                    com.surprising.aeron.protocol.CoreOrderPreflightCodec.decode(response.data()));
        }
        return new PreflightResult(response.resultCode(), null);
    }

    public java.util.List<com.surprising.aeron.protocol.CoreProtocolModels.CoreAlgoOrderView>
            algoOrders(long userId, String instrumentId, long dueAtEpochMillis, int limit) {
        CoreResponse response =
                clients.query(
                        CoreMessageType.ALGO_ORDER_QUERY,
                        UUID.randomUUID(),
                        userId,
                        com.surprising.aeron.protocol.CoreAlgoOrderCodec.encodeQuery(
                                userId, 0, instrumentId, dueAtEpochMillis, limit));
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode().name() + ": Aeron algo query failed");
        return com.surprising.aeron.protocol.CoreAlgoOrderCodec.decodeList(response.data());
    }

    public com.surprising.aeron.protocol.CoreProtocolModels.CoreAlgoOrderView algoOrder(
            long userId, long algoOrderId) {
        CoreResponse response =
                clients.query(
                        CoreMessageType.ALGO_ORDER_QUERY,
                        UUID.randomUUID(),
                        userId,
                        com.surprising.aeron.protocol.CoreAlgoOrderCodec.encodeQuery(
                                userId, algoOrderId, "", 0, 1));
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode().name() + ": Aeron algo query failed");
        return com.surprising.aeron.protocol.CoreAlgoOrderCodec.decodeList(response.data()).stream()
                .findFirst()
                .orElse(null);
    }

    public java.util.List<com.surprising.aeron.protocol.CoreProtocolModels.CoreCancelAllAfterView>
            cancelAllAfterTimers(
                    long userId, String symbolScope, long dueAtEpochMillis, int limit) {
        CoreResponse response =
                clients.query(
                        CoreMessageType.CANCEL_ALL_AFTER_QUERY,
                        UUID.randomUUID(),
                        userId,
                        com.surprising.aeron.protocol.CoreCancelAllAfterCodec.encodeQuery(
                                userId, symbolScope, dueAtEpochMillis, limit));
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                () -> response.resultCode().name() + ": Aeron cancel-all-after query failed");
        return com.surprising.aeron.protocol.CoreCancelAllAfterCodec.decodeList(response.data());
    }

    public record PreflightResult(
            CoreResultCode resultCode,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderPreflightView view) {
        public boolean accepted() {
            return resultCode == CoreResultCode.NONE && view != null;
        }
    }
}
