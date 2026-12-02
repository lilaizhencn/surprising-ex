package com.surprising.derivatives.lifecycle.support;

import com.surprising.aeron.client.AeronClientPool;
import com.surprising.aeron.protocol.CoreLiquidationWorkCodec;
import com.surprising.aeron.protocol.CoreLiquidationWorkView;
import com.surprising.aeron.protocol.CoreMessageType;
import com.surprising.aeron.protocol.CoreResponse;
import com.surprising.aeron.protocol.CoreResultCode;
import com.surprising.aeron.protocol.ResponseStatus;
import com.surprising.product.api.ProductLine;
import java.util.UUID;

/** Shared Aeron Core query/command response validation helpers for derivatives lifecycle gateways. */
public final class AeronGatewaySupport {

    private AeronGatewaySupport() {
    }

    public static CoreResponse queryOk(AeronClientPool clients, CoreMessageType type, byte[] payload, String errorSuffix) {
        return queryOk(clients, type, payload, false, errorSuffix);
    }

    public static CoreResponse queryOk(AeronClientPool clients, CoreMessageType type, byte[] payload,
                                       boolean requireNoResultCode, String errorSuffix) {
        CoreResponse response = clients.query(type, UUID.randomUUID(), 0, payload);
        if (response.status() != ResponseStatus.OK
                || (requireNoResultCode && response.resultCode() != CoreResultCode.NONE)) {
            throw new IllegalStateException(response.resultCode() + ": " + errorSuffix);
        }
        return response;
    }

    public static CoreLiquidationWorkView queryLiquidationWork(AeronClientPool clients, ProductLine productLine,
                                                               CoreLiquidationWorkView.Purpose purpose,
                                                               long afterLiquidationId, int limit, int maxBytes,
                                                               boolean requireNoResultCode, String errorSuffix) {
        CoreResponse response = queryOk(clients, CoreMessageType.LIQUIDATION_WORK_QUERY,
                CoreLiquidationWorkCodec.encodeQuery(productLine, purpose, afterLiquidationId, limit, maxBytes),
                requireNoResultCode, errorSuffix);
        return CoreLiquidationWorkCodec.decodeWork(response.data());
    }

    public static CoreResponse commandApplied(AeronClientPool clients, CoreMessageType type, UUID commandId,
                                              byte[] payload, boolean allowDuplicate, String errorSuffix) {
        CoreResponse response = clients.command(type, commandId, 0, payload);
        if (response.commandStatus() != ResponseStatus.APPLIED
                && (!allowDuplicate || response.commandStatus() != ResponseStatus.DUPLICATE)) {
            throw new IllegalStateException(response.resultCode() + ": " + errorSuffix);
        }
        return response;
    }
}
