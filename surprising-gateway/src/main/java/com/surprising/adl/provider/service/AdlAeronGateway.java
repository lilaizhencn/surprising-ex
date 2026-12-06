package com.surprising.adl.provider.service;

import static com.surprising.derivatives.lifecycle.support.AeronGatewaySupport.*;

import com.surprising.adl.provider.config.AdlProperties;
import com.surprising.aeron.client.AeronClientPool;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class AdlAeronGateway {
    private final AeronClientPool clients;
    private final ProductLine productLine;

    public AdlAeronGateway(AdlProperties properties, AeronClientPool clients) {
        this.productLine = properties.getProductLine();
        this.clients = clients;
    }

    public List<CoreAdlCandidateView> candidates(String asset, int limit) {
        var response =
                queryOk(
                        clients,
                        CoreMessageType.ADL_CANDIDATE_QUERY,
                        CoreAdlQueryCodec.encodeQuery(asset, limit),
                        "Aeron ADL candidate query failed");
        return CoreAdlQueryCodec.decodeCandidates(response.data());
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
                false,
                "Aeron ADL work query failed");
    }

    public void execute(UUID commandId, byte[] payload) {
        commandApplied(
                clients,
                CoreMessageType.EXECUTE_ADL,
                commandId,
                payload,
                false,
                "Aeron ADL command rejected");
    }
}
