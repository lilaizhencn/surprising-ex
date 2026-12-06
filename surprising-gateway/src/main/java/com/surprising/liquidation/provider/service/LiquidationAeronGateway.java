package com.surprising.liquidation.provider.service;

import static com.surprising.derivatives.lifecycle.support.AeronGatewaySupport.*;

import com.surprising.aeron.client.AeronClientPool;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.liquidation.provider.config.LiquidationProperties;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class LiquidationAeronGateway {
    private final LiquidationProperties properties;
    private final AeronClientPool clients;

    public LiquidationAeronGateway(LiquidationProperties properties, AeronClientPool clients) {
        this.properties = properties;
        this.clients = clients;
    }

    public CoreLiquidationWorkView work(long afterLiquidationId, int limit, int maxBytes) {
        return queryLiquidationWork(
                clients,
                properties.getProductLine(),
                CoreLiquidationWorkView.Purpose.EXECUTION,
                afterLiquidationId,
                limit,
                maxBytes,
                false,
                "Aeron liquidation work query failed");
    }

    public CoreLiquidationBatchResultView executeBatch(
            CoreLiquidationWorkView work, long liquidationFeeRatePpm, int maxRiskScanUsers) {
        var command =
                ExecuteLiquidationBatchCommand.fromWork(
                        work, liquidationFeeRatePpm, maxRiskScanUsers);
        byte[] payload = TradingCommandCodec.encodeExecuteLiquidationBatch(command);
        // A risk page can advance within the same lastUserId (lane/position cursor).
        // Each new scheduling attempt is a new command; transport retries retain this id.
        UUID commandId =
                command.riskScanContinuation() == null
                        ? stableBatchCommandId(payload)
                        : UUID.randomUUID();
        var response =
                commandApplied(
                        clients,
                        CoreMessageType.EXECUTE_LIQUIDATION_BATCH,
                        commandId,
                        payload,
                        true,
                        "Aeron liquidation batch rejected");
        return CoreLiquidationBatchResultCodec.decode(response.data());
    }

    public CoreRiskScanControlView riskScanControl() {
        var response =
                queryOk(
                        clients,
                        CoreMessageType.RISK_SCAN_CONTROL_QUERY,
                        new byte[0],
                        "Aeron risk scan control query failed");
        return CoreRiskScanControlCodec.decodeView(response.data());
    }

    public void continueRiskScan(int maxUsers) {
        commandApplied(
                clients,
                CoreMessageType.CONTINUE_RISK_SCAN,
                UUID.randomUUID(),
                TradingCommandCodec.encodeContinueRiskScan(new ContinueRiskScanCommand(maxUsers)),
                false,
                "Aeron risk scan continuation rejected");
    }

    UUID stableBatchCommandId(byte[] canonicalPayload) {
        byte[] productLine = properties.getProductLine().name().getBytes(StandardCharsets.UTF_8);
        ByteBuffer identity =
                ByteBuffer.allocate(Integer.BYTES + productLine.length + canonicalPayload.length)
                        .putInt(productLine.length)
                        .put(productLine)
                        .put(canonicalPayload);
        return UUID.nameUUIDFromBytes(identity.array());
    }
}
