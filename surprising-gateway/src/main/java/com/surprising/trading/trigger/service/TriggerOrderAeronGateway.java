package com.surprising.trading.trigger.service;

import com.surprising.aeron.client.AeronClientPool;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.model.TriggerOrderResponse;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletionStage;
import org.springframework.stereotype.Service;

@Service
public final class TriggerOrderAeronGateway {
    private final AeronClientPool clients;

    public TriggerOrderAeronGateway(AeronClientPool clients) {
        this.clients = Objects.requireNonNull(clients, "clients");
    }

    public CoreResponse command(CoreMessageType type, UUID id, long userId, byte[] payload) {
        CoreResponse response = clients.command(type, id, userId, payload);
        Guards.rejectStateIf(
                response.commandStatus() != ResponseStatus.APPLIED,
                () -> response.resultCode().name());
        return response;
    }

    public CompletionStage<CoreResponse> commandAsync(
            CoreMessageType type, UUID id, long userId, byte[] payload) {
        return clients.commandAsync(type, id, userId, payload)
                .thenApply(response -> {
                    Guards.rejectStateIf(
                            response.commandStatus() != ResponseStatus.APPLIED,
                            () -> response.resultCode().name());
                    return response;
                });
    }

    public CoreTriggerOrderStateView place(UUID id, long userId, PlaceTriggerOrderCommand view) {
        CoreResponse response =
                command(
                        CoreMessageType.PLACE_TRIGGER_ORDER,
                        id,
                        userId,
                        CoreTriggerOrderCodec.encodePlacement(view));
        return CoreTriggerOrderCodec.decodeList(response.data()).stream()
                .findFirst()
                .orElseThrow(() ->
                        new IllegalStateException("Aeron trigger placement returned no state"));
    }

    public CompletionStage<CoreTriggerOrderStateView> placeAsync(
            UUID id, long userId, PlaceTriggerOrderCommand view) {
        return commandAsync(
                        CoreMessageType.PLACE_TRIGGER_ORDER,
                        id,
                        userId,
                        CoreTriggerOrderCodec.encodePlacement(view))
                .thenApply(response ->
                        CoreTriggerOrderCodec.decodeList(response.data()).stream()
                                .findFirst()
                                .orElseThrow(() ->
                                        new IllegalStateException(
                                                "Aeron trigger placement returned no state")));
    }

    public List<CoreTriggerOrderStateView> placeOcoPair(
            UUID id, long userId, List<PlaceTriggerOrderCommand> legs) {
        return CoreTriggerOrderCodec.decodeList(
                command(
                                CoreMessageType.PLACE_TRIGGER_OCO_PAIR,
                                id,
                                userId,
                                CoreTriggerOrderCodec.encodePlacementList(legs))
                        .data());
    }

    public CompletionStage<List<CoreTriggerOrderStateView>> placeOcoPairAsync(
            UUID id, long userId, List<PlaceTriggerOrderCommand> legs) {
        return commandAsync(
                        CoreMessageType.PLACE_TRIGGER_OCO_PAIR,
                        id,
                        userId,
                        CoreTriggerOrderCodec.encodePlacementList(legs))
                .thenApply(response -> CoreTriggerOrderCodec.decodeList(response.data()));
    }

    public List<CoreTriggerOrderStateView> openOrders(
            long userId, String instrumentId, long before, int limit) {
        return openOrders(userId, instrumentId, before, limit, null);
    }

    public List<CoreTriggerOrderStateView> openOrders(
            long userId,
            String instrumentId,
            long before,
            int limit,
            CoreTriggerOrderStatus status) {
        return openOrders(userId, instrumentId, before, limit, status, 0);
    }

    public List<CoreTriggerOrderStateView> openOrders(
            long userId,
            String instrumentId,
            long before,
            int limit,
            CoreTriggerOrderStatus status,
            long expiresBeforeEpochMillis) {
        return query(
                CoreMessageType.USER_OPEN_TRIGGER_ORDERS_QUERY,
                userId,
                0,
                instrumentId,
                before,
                limit,
                status,
                expiresBeforeEpochMillis);
    }

    public List<CoreTriggerOrderStateView> query(
            long userId,
            long triggerOrderId,
            String instrumentId,
            long before,
            int limit,
            CoreTriggerOrderStatus status) {
        return query(
                CoreMessageType.TRIGGER_ORDER_QUERY,
                userId,
                triggerOrderId,
                instrumentId,
                before,
                limit,
                status,
                0);
    }

    private List<CoreTriggerOrderStateView> query(
            CoreMessageType messageType,
            long userId,
            long triggerOrderId,
            String instrumentId,
            long before,
            int limit,
            CoreTriggerOrderStatus status,
            long expiresBeforeEpochMillis) {
        CoreResponse response =
                clients.query(
                        messageType,
                        UUID.randomUUID(),
                        userId,
                        CoreTriggerOrderCodec.encodeQuery(
                                new CoreTriggerOrderQuery(
                                        triggerOrderId,
                                        instrumentId,
                                        before,
                                        limit,
                                        status,
                                        expiresBeforeEpochMillis)));
        requireOk(response);
        return CoreTriggerOrderCodec.decodeList(response.data());
    }

    public List<CoreTriggerOrderStateView> expiredOrders(long epochMillis, int limit) {
        return openOrders(0, null, 0, limit, CoreTriggerOrderStatus.PENDING, epochMillis);
    }

    public CoreTriggerOrderStateView get(long userId, long triggerOrderId) {
        CoreResponse response =
                clients.query(
                        CoreMessageType.TRIGGER_ORDER_QUERY,
                        UUID.randomUUID(),
                        userId,
                        CoreTriggerOrderCodec.encodeQuery(
                                new CoreTriggerOrderQuery(triggerOrderId, "", 0, 1)));
        if (response.status() == ResponseStatus.REJECTED
                && response.resultCode() == CoreResultCode.ENTITY_NOT_FOUND) return null;
        requireOk(response);
        return CoreTriggerOrderCodec.decodeList(response.data()).stream().findFirst().orElse(null);
    }

    public CompletionStage<CoreTriggerOrderStateView> getAsync(long userId, long triggerOrderId) {
        return clients.queryAsync(
                        CoreMessageType.TRIGGER_ORDER_QUERY,
                        UUID.randomUUID(),
                        userId,
                        CoreTriggerOrderCodec.encodeQuery(
                                new CoreTriggerOrderQuery(triggerOrderId, "", 0, 1)))
                .thenApply(response -> {
                    if (response.status() == ResponseStatus.REJECTED
                            && response.resultCode() == CoreResultCode.ENTITY_NOT_FOUND)
                        return null;
                    requireOk(response);
                    return CoreTriggerOrderCodec.decodeList(response.data()).stream()
                            .findFirst()
                            .orElse(null);
                });
    }

    public static UUID cancellationCommandId(long userId, long id) {
        Guards.rejectIf(userId <= 0 || id <= 0, "userId and triggerOrderId must be positive");
        return stable("TRIGGER_CANCEL:" + userId + ':' + id);
    }

    public void cancel(long userId, long id) {
        command(
                CoreMessageType.CANCEL_TRIGGER_ORDER,
                cancellationCommandId(userId, id),
                userId,
                CoreTriggerOrderCodec.encodeId(id));
    }

    public CompletionStage<CoreResponse> cancelAsync(long userId, long id) {
        return commandAsync(
                CoreMessageType.CANCEL_TRIGGER_ORDER,
                cancellationCommandId(userId, id),
                userId,
                CoreTriggerOrderCodec.encodeId(id));
    }

    public void claim(long id, long sequence, long price, long at) {
        command(
                CoreMessageType.CLAIM_TRIGGER_ORDER,
                stable("TRIGGER_CLAIM:" + id + ':' + sequence),
                0,
                CoreTriggerOrderCodec.encodeClaim(id, sequence, price, at));
    }

    public void execute(long id, long sequence, long price, long at) {
        command(
                CoreMessageType.EXECUTE_TRIGGER_ORDER,
                stable("TRIGGER_EXECUTE:" + id + ':' + sequence),
                0,
                CoreTriggerOrderCodec.encodeExecute(id, sequence, price, at));
    }

    public void complete(long id, boolean success, long placedOrderId, String reason, long at) {
        command(
                CoreMessageType.COMPLETE_TRIGGER_ORDER,
                stable("TRIGGER_COMPLETE:" + id + ':' + placedOrderId),
                0,
                CoreTriggerOrderCodec.encodeComplete(id, success, placedOrderId, reason, at));
    }

    public void updateTrailing(long id, long highest, long lowest, long activatedAt) {
        command(
                CoreMessageType.UPDATE_TRIGGER_TRAILING,
                stable("TRIGGER_TRAILING:" + id + ':' + highest + ':' + lowest),
                0,
                CoreTriggerOrderCodec.encodeTrailing(id, highest, lowest, activatedAt));
    }

    public void expire(long id, long expiredAt) {
        command(
                CoreMessageType.EXPIRE_TRIGGER_ORDER,
                stable("TRIGGER_EXPIRE:" + id + ':' + expiredAt),
                0,
                CoreTriggerOrderCodec.encodeLifecycle(id, expiredAt));
    }

    public void retry(long id, long staleBefore, long retryAt) {
        command(
                CoreMessageType.RETRY_TRIGGER_ORDER,
                stable("TRIGGER_RETRY:" + id + ':' + retryAt),
                0,
                CoreTriggerOrderCodec.encodeLifecycle(id, staleBefore));
    }

    private void requireOk(CoreResponse response) {
        Guards.rejectStateIf(
                response.status() != ResponseStatus.OK,
                response.resultCode().name() + ": Aeron trigger query failed");
    }

    private static UUID stable(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public static TriggerOrderResponse response(CoreTriggerOrderStateView value) {
        if (value == null) return null;
        return new TriggerOrderResponse(
                value.triggerOrderId(),
                value.userId(),
                empty(value.clientTriggerOrderId()),
                empty(value.ocoGroupId()),
                value.instrumentId(),
                OrderSide.valueOf(value.side().name()),
                TriggerOrderType.valueOf(value.triggerType().name()),
                TriggerCondition.valueOf(value.triggerCondition().name()),
                value.triggerPriceTicks(),
                value.activationPriceTicks() == 0 ? null : value.activationPriceTicks(),
                value.callbackRatePpm() == 0 ? null : value.callbackRatePpm(),
                value.highestPriceTicks() == 0 ? null : value.highestPriceTicks(),
                value.lowestPriceTicks() == 0 ? null : value.lowestPriceTicks(),
                value.activatedAtEpochMillis() == 0
                        ? null
                        : Instant.ofEpochMilli(value.activatedAtEpochMillis()),
                OrderType.valueOf(value.orderType().name()),
                TimeInForce.valueOf(value.timeInForce().name()),
                value.priceTicks(),
                value.quantitySteps(),
                MarginMode.valueOf(value.marginMode().name()),
                PositionSide.valueOf(value.positionSide().name()),
                TriggerOrderStatus.valueOf(value.status().name()),
                value.placedOrderId() == 0 ? null : value.placedOrderId(),
                value.triggerSequence() == 0 ? null : value.triggerSequence(),
                value.triggeredPriceTicks() == 0 ? null : value.triggeredPriceTicks(),
                empty(value.rejectReason()),
                value.expiresAtEpochMillis() == 0
                        ? null
                        : Instant.ofEpochMilli(value.expiresAtEpochMillis()),
                value.triggeredAtEpochMillis() == 0
                        ? null
                        : Instant.ofEpochMilli(value.triggeredAtEpochMillis()),
                Instant.ofEpochMilli(value.createdAtEpochMillis()),
                Instant.ofEpochMilli(value.updatedAtEpochMillis()),
                com.surprising.trading.api.model.TradingApiModels.TriggerPriceSource.valueOf(
                        value.priceSource().name()));
    }

    private static String empty(String value) {
        return Guards.isEmpty(value) ? null : value;
    }
}
