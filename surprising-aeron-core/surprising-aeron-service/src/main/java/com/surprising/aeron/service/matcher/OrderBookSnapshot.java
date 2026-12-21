package com.surprising.aeron.service.matcher;

import com.surprising.aeron.config.CoreCapacities;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.product.api.ProductLine;
import java.util.*;

/** 原生订单簿快照清单，配对产品线、拓扑、Core 水位与业务哈希、引擎哈希、注册表和有序订单簿。账户和原生订单簿的逐项核对仍由恢复引擎负责。 */
public record OrderBookSnapshot(
        ProductLine productLine,
        CoreCapacities topology,
        long snapshotId,
        long coreSequence,
        long matcherSequence,
        List<ShardProgress> matcherShardProgress,
        long coreBusinessStateHash,
        int engineStateHash,
        Map<String, Integer> symbols,
        Set<Long> users,
        List<BookImage> books) {
    /** 保存一份订单簿分片的执行进度，把分片身份和已经到达的撮合序号放在一起。 */
    public record ShardProgress(int matcherShardId, long matcherSequence) {
        public ShardProgress {
            CoreGuards.rejectIf(
                    matcherShardId < -1 || matcherSequence < 0, "invalid matcher shard progress");
        }
    }

    public OrderBookSnapshot {
        CoreGuards.rejectIf(
                productLine == null
                        || topology == null
                        || snapshotId <= 0
                        || coreSequence < 0
                        || matcherSequence < 0
                        || matcherShardProgress == null
                        || symbols == null
                        || users == null
                        || books == null,
                "invalid matcher snapshot manifest");
        symbols = Collections.unmodifiableMap(new TreeMap<>(symbols));
        users = Collections.unmodifiableSet(new TreeSet<>(users));
        matcherShardProgress = List.copyOf(matcherShardProgress);
        books = List.copyOf(books);
        symbols.forEach((name, id) ->
                CoreGuards.rejectIf(
                        id == null || !Integer.toString(id).equals(name) || id <= 0,
                        "invalid matcher instrumentId registry"));
        for (Long userId : users) {
            CoreGuards.rejectIf(userId == null || userId <= 0, "invalid matcher registries");
        }
        CoreGuards.rejectIf(
                matcherShardProgress.size() != topology.matchingEngineCount() + 1,
                "incomplete matcher shard progress");
        for (int progressIndex = 0; progressIndex < matcherShardProgress.size(); progressIndex++) {
            CoreGuards.rejectIf(
                    matcherShardProgress.get(progressIndex).matcherShardId() != progressIndex - 1,
                    "invalid matcher shard progress");
        }
        int previous = 0;
        for (var book : books) {
            CoreGuards.rejectIf(
                    book.symbolId() <= previous
                            || !symbols.containsKey(Integer.toString(book.symbolId())),
                    "duplicate, unordered or unknown order book");
            previous = book.symbolId();
        }
    }

    public record BookImage(int symbolId, byte[] data) {
        public BookImage {
            CoreGuards.rejectIf(
                    symbolId <= 0 || data == null || data.length == 0, "invalid order book image");
            data = data.clone();
        }

        @Override
        public byte[] data() {
            return data.clone();
        }

        int stateHash() {
            return symbolId * 31 + Arrays.hashCode(data);
        }
    }

    public void verifyCoreManifest(
            ProductLine expectedProductLine,
            long expectedCoreSequence,
            long expectedBusinessStateHash) {
        if (expectedProductLine != productLine
                || expectedCoreSequence != coreSequence
                || expectedBusinessStateHash != coreBusinessStateHash) {
            throw new IllegalStateException(
                    "Core and matcher snapshot manifests do not match"
                            + " (productLine="
                            + productLine
                            + '/'
                            + expectedProductLine
                            + ", coreSequence="
                            + coreSequence
                            + '/'
                            + expectedCoreSequence
                            + ", businessStateHash="
                            + coreBusinessStateHash
                            + '/'
                            + expectedBusinessStateHash
                            + ')');
        }
    }
}
