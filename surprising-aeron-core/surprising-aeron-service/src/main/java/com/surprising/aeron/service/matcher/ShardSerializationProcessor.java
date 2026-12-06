package com.surprising.aeron.service.matcher;

import com.surprising.aeron.protocol.CoreGuards;
import exchange.core2.core.ExchangeApi;
import exchange.core2.core.common.cmd.OrderCommand;
import exchange.core2.core.common.config.InitialStateConfiguration;
import exchange.core2.core.processors.journaling.*;
import java.io.IOException;
import java.util.NavigableMap;
import java.util.function.Function;
import net.openhft.chronicle.bytes.BytesIn;
import net.openhft.chronicle.bytes.WriteBytesMarshallable;

/** 单分片原生序列化适配器：将本地 0 号路由模块映射为全局分片编号。 */
final class ShardSerializationProcessor implements ISerializationProcessor {
    private final ISerializationProcessor delegate;
    private final int shardId;

    ShardSerializationProcessor(ISerializationProcessor delegate, int shardId) {
        CoreGuards.rejectIf(delegate == null || shardId < 0, "invalid shard serializer");
        this.delegate = delegate;
        this.shardId = shardId;
    }

    private int globalInstance(SerializedModuleType type, int localInstance) {
        if (type == SerializedModuleType.MATCHING_ENGINE_ROUTER) {
            CoreGuards.rejectStateIf(
                    localInstance != 0, "synchronous matcher local module must be zero");
            return shardId;
        }
        return localInstance;
    }

    @Override
    public boolean storeData(
            long snapshotId,
            long sequence,
            long timestampNs,
            SerializedModuleType type,
            int instanceId,
            WriteBytesMarshallable writer) {
        return delegate.storeData(
                snapshotId, sequence, timestampNs, type, globalInstance(type, instanceId), writer);
    }

    @Override
    public <T> T loadData(
            long snapshotId,
            SerializedModuleType type,
            int instanceId,
            Function<BytesIn, T> reader) {
        return delegate.loadData(snapshotId, type, globalInstance(type, instanceId), reader);
    }

    @Override
    public boolean checkSnapshotExists(long snapshotId, SerializedModuleType type, int instanceId) {
        return delegate.checkSnapshotExists(snapshotId, type, globalInstance(type, instanceId));
    }

    @Override
    public void writeToJournal(OrderCommand cmd, long dSeq, boolean eob) throws IOException {
        delegate.writeToJournal(cmd, dSeq, eob);
    }

    @Override
    public void enableJournaling(long afterSeq, ExchangeApi api) {
        delegate.enableJournaling(afterSeq, api);
    }

    @Override
    public NavigableMap<Long, SnapshotDescriptor> findAllSnapshotPoints() {
        return delegate.findAllSnapshotPoints();
    }

    @Override
    public void replayJournalStep(long snapshotId, long seqFrom, long seqTo, ExchangeApi api) {
        delegate.replayJournalStep(snapshotId, seqFrom, seqTo, api);
    }

    @Override
    public long replayJournalFull(InitialStateConfiguration initialState, ExchangeApi api) {
        return delegate.replayJournalFull(initialState, api);
    }

    @Override
    public void replayJournalFullAndThenEnableJouraling(
            InitialStateConfiguration initialState, ExchangeApi api) {
        delegate.replayJournalFullAndThenEnableJouraling(initialState, api);
    }
}
