package com.surprising.aeron.service.snapshot;

import com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.service.matcher.*;
import com.surprising.aeron.service.result.CommandResultLog;
import com.surprising.aeron.service.retention.CompletedOrderArchive;
import com.surprising.aeron.service.snapshot.SectionedCoreSnapshotValidation.HeaderManifest;
import com.surprising.aeron.service.snapshot.state.*;
import com.surprising.product.api.ProductLine;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * 把已经按段接收且通过外层 CRC 的负载解成 Core、Matcher 和运行时辅助组件，并核对同一冻结点的哈希、路由与水位。恢复入口随后创建候选运行时、装回各 Lane
 * 状态并激活原生订单簿。解析清单时只使用组件，不启动运行线程。构造约定：禁止实例化静态组件解析工具。
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class SectionedCoreSnapshotParser {
    static Components parse(
            byte[][] payloads,
            ProductLine expectedProductLine,
            com.surprising.aeron.config.LaneTopology deploymentTopology) {
        HeaderManifest manifest =
                SectionedCoreSnapshotValidation.parseHeader(payloads[0], expectedProductLine);
        Map<TradingCore.SourceKey, Long> sourceSequences = parseSources(payloads[1]);
        Map<UUID, CommandResultLog.StoredResult> commandResults = parseResults(payloads[2]);
        OrderBookSnapshot matcherSnapshot =
                OrderBookSnapshotCodec.decode(payloads[3], deploymentTopology);
        TradingCoreState tradingState =
                TradingStateSnapshotCodec.decode(payloads[4], manifest.productLine());
        Map<Long, CoreFeePolicyState> feePolicies = CoreFeePolicySnapshotCodec.decode(payloads[5]);
        Map<Long, TransferFundsCommand> pendingTransfers =
                CoreTransferSnapshotCodec.decode(payloads[6]);
        int laneSectionCount = payloads.length - SectionedCoreSnapshotCodec.BASE_SECTION_COUNT;
        if (laneSectionCount != matcherSnapshot.topology().accountLaneCount()) {
            throw new ProtocolException("snapshot account lane section count mismatch");
        }
        List<AccountLaneSnapshot> accountLanes = new ArrayList<>(laneSectionCount);
        for (int index = 0; index < laneSectionCount; index++) {
            accountLanes.add(
                    parseAccountLane(payloads[8 + index], matcherSnapshot.topology(), index));
        }
        SectionedCoreSnapshotValidation.validateAccountLanes(manifest, accountLanes);
        SectionedCoreSnapshotValidation.validatePairing(
                manifest,
                sourceSequences,
                matcherSnapshot,
                tradingState,
                feePolicies,
                pendingTransfers);
        long checksum =
                ByteBuffer.wrap(payloads[payloads.length - 1])
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .getLong();
        CompletedOrderArchive retention = CompletedOrderArchive.decode(payloads[7]);
        return new Components(
                manifest.productLine(),
                manifest.appliedCommandCount(),
                commandResults,
                sourceSequences,
                matcherSnapshot,
                tradingState,
                feePolicies,
                pendingTransfers,
                retention,
                accountLanes,
                manifest,
                checksum);
    }

    private static AccountLaneSnapshot parseAccountLane(
            byte[] payload, com.surprising.aeron.config.LaneTopology topology, int expectedLaneId) {
        ByteBuffer lane = wrap(payload);
        if (lane.remaining() < Integer.BYTES * 2 + Long.BYTES * 5) {
            throw new ProtocolException("truncated account lane section");
        }
        int laneId = lane.getInt();
        if (laneId != expectedLaneId)
            throw new ProtocolException("account lane section route mismatch");
        long revision = lane.getLong();
        long appliedSequence = lane.getLong();
        long committedSequence = lane.getLong();
        long localStateHash = lane.getLong();
        long localFundsHash = lane.getLong();
        int userCount = readCount(lane, 1_000_000, "account lane user");
        int userBytes = Math.multiplyExact(userCount, Long.BYTES);
        if (lane.remaining() != userBytes)
            throw new ProtocolException("invalid account lane user section length");
        List<Long> userIds = new ArrayList<>(userCount);
        for (int index = 0; index < userCount; index++) {
            long userId = lane.getLong();
            if (topology.accountLaneId(userId) != laneId) {
                throw new ProtocolException("account lane user route mismatch");
            }
            userIds.add(userId);
        }
        try {
            return new AccountLaneSnapshot(
                    laneId,
                    revision,
                    appliedSequence,
                    committedSequence,
                    localStateHash,
                    localFundsHash,
                    userIds);
        } catch (IllegalArgumentException exception) {
            throw new ProtocolException("invalid account lane snapshot: " + exception.getMessage());
        }
    }

    private static Map<TradingCore.SourceKey, Long> parseSources(byte[] payload) {
        ByteBuffer sources = wrap(payload);
        int sourceCount =
                readCount(sources, TradingCore.Limits.MAX_SOURCE_SEQUENCES, "source sequence");
        if (sources.remaining()
                != (long) sourceCount * SectionedCoreSnapshotCodec.SOURCE_SEQUENCE_LENGTH) {
            throw new ProtocolException("invalid snapshot source section length");
        }
        Map<TradingCore.SourceKey, Long> sourceSequences = new LinkedHashMap<>();
        for (int index = 0; index < sourceCount; index++) {
            CommandSource source = CommandSource.fromWireCode(sources.getInt());
            long sourceId = sources.getLong();
            long sequence = sources.getLong();
            if (sequence < 0
                    || sourceSequences.put(new TradingCore.SourceKey(source, sourceId), sequence)
                            != null) {
                throw new ProtocolException("invalid snapshot source sequence");
            }
        }
        return sourceSequences;
    }

    private static Map<UUID, CommandResultLog.StoredResult> parseResults(byte[] payload) {
        ByteBuffer results = wrap(payload);
        int resultCount = readCount(results, TradingCore.Limits.MAX_IDEMPOTENCY_RESULTS, "result");
        Map<UUID, CommandResultLog.StoredResult> commandResults = new LinkedHashMap<>();
        for (int index = 0; index < resultCount; index++) {
            SnapshotResult result = readResult(results);
            if (commandResults.put(result.commandId(), result.value()) != null) {
                throw new ProtocolException("invalid duplicate snapshot command result");
            }
        }
        requireConsumed(results, "results");
        return commandResults;
    }

    private static SnapshotResult readResult(ByteBuffer source) {
        if (source.remaining() < Integer.BYTES)
            throw new ProtocolException("truncated snapshot command result");
        int encodedLength = source.getInt();
        if (encodedLength < SectionedCoreSnapshotCodec.RESULT_FIXED_LENGTH
                || encodedLength > source.remaining()) {
            throw new ProtocolException("invalid snapshot command result length");
        }
        int limit = source.limit();
        source.limit(source.position() + encodedLength);
        UUID commandId = new UUID(source.getLong(), source.getLong());
        byte[] fingerprint = new byte[CommandFingerprint.LENGTH];
        source.get(fingerprint);
        ResponseStatus status = ResponseStatus.fromWireCode(source.getInt());
        CoreResultCode resultCode = CoreResultCode.fromWireCode(source.getInt());
        long appliedCommandCount = source.getLong();
        long retentionSequence = source.getLong();
        int responseLength = source.getInt();
        if (appliedCommandCount < 0
                || retentionSequence <= 0
                || responseLength < 0
                || responseLength != source.remaining()) {
            throw new ProtocolException("invalid snapshot command result metadata");
        }
        byte[] responseData = new byte[responseLength];
        source.get(responseData);
        source.limit(limit);
        return new SnapshotResult(
                commandId,
                new CommandResultLog.StoredResult(
                        CommandFingerprint.fromBytes(fingerprint),
                        status,
                        resultCode,
                        appliedCommandCount,
                        responseData,
                        retentionSequence));
    }

    private static int readCount(ByteBuffer buffer, int maximum, String label) {
        if (buffer.remaining() < Integer.BYTES)
            throw new ProtocolException("truncated snapshot " + label + " count");
        int count = buffer.getInt();
        if (count < 0 || count > maximum)
            throw new ProtocolException("invalid snapshot " + label + " count");
        return count;
    }

    private static ByteBuffer wrap(byte[] payload) {
        return ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void requireConsumed(ByteBuffer buffer, String section) {
        if (buffer.hasRemaining())
            throw new ProtocolException("snapshot " + section + " section has trailing garbage");
    }

    /** 解析一条幂等记录时使用的 UUID 与结果值配对，不是新执行业务产生的响应。 */
    private record SnapshotResult(UUID commandId, CommandResultLog.StoredResult value) {}

    /** 已经解码并完成组件配对的输入集合。保留状态与原生模块引用以及待移交的终态索引，可用于查看清单或准备、激活恢复运行时。 */
    record Components(
            ProductLine productLine,
            long appliedCommandCount,
            Map<UUID, CommandResultLog.StoredResult> commandResults,
            Map<TradingCore.SourceKey, Long> sourceSequences,
            OrderBookSnapshot matcherSnapshot,
            TradingCoreState tradingState,
            Map<Long, CoreFeePolicyState> feePolicies,
            Map<Long, TransferFundsCommand> pendingTransfers,
            CompletedOrderArchive retention,
            List<AccountLaneSnapshot> accountLanes,
            HeaderManifest manifest,
            long checksum) {
        TradingCore restore(
                ProductLine expectedProductLine,
                com.surprising.aeron.config.CoreRuntimeConfiguration configuration,
                boolean activate) {
            requireProductLine(expectedProductLine);
            TradingCore candidate = null;
            try {
                com.surprising.aeron.service.core.AccountBook.validateAccountLaneSnapshotManifest(
                        accountLanes,
                        manifest.appliedCommandCount(),
                        tradingState,
                        matcherSnapshot.topology());
                candidate =
                        TradingCore.prepareRestore(
                                productLine,
                                appliedCommandCount,
                                commandResults,
                                sourceSequences,
                                tradingState,
                                retention,
                                matcherSnapshot,
                                manifest.projectionSequence(),
                                feePolicies,
                                pendingTransfers,
                                configuration);
                candidate.restoreAccountLaneSnapshots(accountLanes, manifest.appliedCommandCount());
                if (activate) candidate.activate();
                return candidate;
            } catch (RuntimeException exception) {
                if (candidate == null) retention.close();
                if (candidate != null) {
                    try {
                        candidate.close();
                    } catch (RuntimeException closeFailure) {
                        exception.addSuppressed(closeFailure);
                    }
                }
                throw new com.surprising.aeron.protocol.ProtocolException(
                        "invalid restored snapshot state: " + exception.getMessage(), exception);
            }
        }

        CoreSnapshotManifest manifest(ProductLine expectedProductLine) {
            requireProductLine(expectedProductLine);
            return new CoreSnapshotManifest(
                    productLine,
                    SectionedCoreSnapshotCodec.VERSION,
                    manifest.snapshotId(),
                    manifest.clusterTimestamp(),
                    manifest.clusterPosition(),
                    appliedCommandCount,
                    matcherSnapshot.matcherSequence(),
                    manifest.businessStateHash(),
                    matcherSnapshot.engineStateHash(),
                    manifest.sourceSequenceDigest(),
                    matcherSnapshot.topology(),
                    checksum);
        }

        private void requireProductLine(ProductLine expectedProductLine) {
            if (productLine != expectedProductLine) {
                throw new ProtocolException("snapshot product line mismatch: " + productLine);
            }
        }
    }
}
