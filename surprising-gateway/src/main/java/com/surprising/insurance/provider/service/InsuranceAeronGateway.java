package com.surprising.insurance.provider.service;

import static com.surprising.derivatives.lifecycle.support.AeronGatewaySupport.*;

import com.surprising.aeron.client.AeronClientPool;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreLiquidationWorkView;
import com.surprising.insurance.provider.config.InsuranceProperties;
import com.surprising.product.api.ProductLine;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class InsuranceAeronGateway {
    private final AeronClientPool clients;
    private final ProductLine productLine;

    public InsuranceAeronGateway(InsuranceProperties properties, AeronClientPool clients) {
        this.productLine = properties.getProductLine();
        this.clients = clients;
    }

    public CoreLiquidationWorkView resolutionWork(
            CoreLiquidationWorkView.Purpose purpose,
            long afterLiquidationId,
            int limit,
            int maxBytes) {
        return queryLiquidationWork(
                clients,
                productLine,
                purpose,
                afterLiquidationId,
                limit,
                maxBytes,
                true,
                "Aeron insurance work query failed");
    }

    public void command(CoreMessageType type, UUID commandId, byte[] payload) {
        commandApplied(
                clients, type, commandId, payload, false, "Aeron insurance command rejected");
    }

    public long balance(String asset) {
        return CoreStateQueryCodec.decodeTreasuryState(systemFunds()).stream()
                .filter(value -> value.asset().equalsIgnoreCase(asset))
                .mapToLong(value -> value.insuranceBalanceUnits())
                .findFirst()
                .orElse(0L);
    }

    public byte[] systemFunds() {
        return queryOk(
                        clients,
                        CoreMessageType.TREASURY_STATE_QUERY,
                        new byte[0],
                        true,
                        "Aeron treasury query failed")
                .data();
    }
}
