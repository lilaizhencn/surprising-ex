package com.surprising.instrument.api.utils;

import com.surprising.instrument.api.InstrumentEventKeys;
import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.api.client.InstrumentRpcApi;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.product.api.ProductLine;

/** 统一处理各业务模块的合约快照初始化和增量事件校验。 */
public final class InstrumentSnapshotSupport {
    private InstrumentSnapshotSupport() {}

    /** 通过 Instrument 聚合 RPC 加载指定产品线的完整快照。 */
    public static void initialize(
            InstrumentRpcApi instrumentRpcApi,
            InstrumentSnapshotCache snapshotCache,
            ProductLine productLine,
            String serviceName) {
        InstrumentSnapshotResponse snapshot = instrumentRpcApi.snapshot(productLine);
        if (snapshot == null || snapshot.productLine() != productLine) {
            throw new IllegalStateException(serviceName + "合约快照产品线不匹配: " + productLine);
        }
        snapshotCache.replace(productLine, snapshot.instruments(), snapshot.assetScales());
        if (!snapshotCache.initialized(productLine)) {
            throw new IllegalStateException(serviceName + "合约快照未初始化，拒绝启动: " + productLine);
        }
    }

    /** 校验并应用 Instrument 增量事件。 */
    public static void apply(
            InstrumentSnapshotCache snapshotCache,
            String recordKey,
            InstrumentEvent event,
            ProductLine productLine,
            String serviceName) {
        if (event == null
                || event.snapshot() == null
                || event.instrumentId() != event.snapshot().instrumentId()
                || event.changeId() != event.snapshot().lastChangeId()
                || event.status() != event.snapshot().status()
                || event.symbol() == null
                || event.snapshot().symbol() == null
                || !event.symbol().trim().equalsIgnoreCase(event.snapshot().symbol().trim())
                || event.snapshot().contractType() == null
                || event.snapshot().contractType().productLine() != productLine
                || !InstrumentEventKeys.matches(recordKey, event)
                || event.productLine() != productLine)
            throw new IllegalArgumentException(serviceName + "合约事件产品线或 key 不匹配");
        // Kafka can redeliver an event already included in the startup snapshot.
        // Do not block newer hot-listing events behind an older committed version.
        var current = snapshotCache.current(productLine, event.instrumentId());
        if (current.isPresent() && current.get().lastChangeId() >= event.changeId()) return;
        if (!snapshotCache.apply(event))
            throw new IllegalArgumentException(serviceName + "合约事件快照不匹配");
    }
}
