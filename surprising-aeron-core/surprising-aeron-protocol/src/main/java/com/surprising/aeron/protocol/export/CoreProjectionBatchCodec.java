package com.surprising.aeron.protocol.export;

import static java.nio.ByteOrder.LITTLE_ENDIAN;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.export.CoreExportModels.*;
import com.surprising.product.api.ProductLine;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;

/**
 * 纯 JDK 零依赖紧凑二进制编解码器（SPB v1）：用于 Core -> Kafka -> Gateway 投影批次导出。
 *
 * <p>热路径字段（{@code orderChanges}、{@code commandResults}、{@code feeObservations}、{@code
 * balanceFlows}）全量走小端紧凑二进制，消除 Jackson JSON 字符串分配与 Base64 膨胀；
 * 罕见低频字段仅在非空时通过调用方提供的序列化回调按 bitmask 附加编码。
 */
public final class CoreProjectionBatchCodec {
    private static final int MAGIC = 0x01425053; // "SPB\1" in little-endian
    private static final int FLAG_HAS_TAIL = 1;

    private static final ProductLine[] PRODUCT_LINES = ProductLine.values();
    private static final RealtimeFrame.Kind[] FRAME_KINDS = RealtimeFrame.Kind.values();
    private static final CoreMessageType[] MESSAGE_TYPES = CoreMessageType.values();
    private static final ResponseStatus[] RESPONSE_STATUSES = ResponseStatus.values();
    private static final CoreResultCode[] RESULT_CODES = CoreResultCode.values();

    public record RareTail(
            List<CoreAlgoOrderView> algoChanges,
            List<LiquidationChange> liquidationChanges,
            List<CommittedFundingPage> fundingPages,
            List<CommittedDeliveryPage> deliveryPages,
            List<CoreProjectionBatchEvent.PortfolioCutoffEvent> portfolioCutoffs,
            CoreProjectionBatchEvent.StatisticsEvent statistics) {}

    /** 可复用的自动扩容小端字节写入器，供单线程导出器反复复用，减少每批次中间数组分配。 */
    public static final class ScratchBuffer {
        private byte[] data;
        private ByteBuffer view;
        private int pos;

        public ScratchBuffer(int initialCapacity) {
            this.data = new byte[Math.max(256, initialCapacity)];
            this.view = ByteBuffer.wrap(this.data).order(LITTLE_ENDIAN);
        }

        void reset() {
            pos = 0;
        }

        private void ensure(int extra) {
            int needed = pos + extra;
            if (needed <= data.length) return;
            int nextCap = data.length;
            while (nextCap < needed) nextCap = nextCap << 1;
            data = Arrays.copyOf(data, nextCap);
            view = ByteBuffer.wrap(data).order(LITTLE_ENDIAN);
        }

        void putByte(byte v) {
            ensure(1);
            data[pos++] = v;
        }

        void putShort(short v) {
            ensure(2);
            view.putShort(pos, v);
            pos += 2;
        }

        void putInt(int v) {
            ensure(4);
            view.putInt(pos, v);
            pos += 4;
        }

        void putLong(long v) {
            ensure(8);
            view.putLong(pos, v);
            pos += 8;
        }

        void putBytes(byte[] src) {
            if (src == null || src.length == 0) return;
            ensure(src.length);
            System.arraycopy(src, 0, data, pos, src.length);
            pos += src.length;
        }

        void putNullableString(String value) {
            if (value == null) {
                putInt(-1);
                return;
            }
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            putInt(utf8.length);
            putBytes(utf8);
        }

        byte[] toByteArray() {
            return Arrays.copyOf(data, pos);
        }
    }

    private CoreProjectionBatchCodec() {}

    public static boolean isBinary(byte[] bytes) {
        return bytes != null
                && bytes.length >= 4
                && bytes[0] == 'S'
                && bytes[1] == 'P'
                && bytes[2] == 'B'
                && bytes[3] == 1;
    }

    public static byte[] encode(
            CoreProjectionBatchEvent event,
            ScratchBuffer buf,
            Function<RareTail, byte[]> rareTailEncoder) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(buf, "buf");
        buf.reset();
        boolean hasRareTail =
                !event.algoChanges().isEmpty()
                        || !event.liquidationChanges().isEmpty()
                        || !event.fundingPages().isEmpty()
                        || !event.deliveryPages().isEmpty()
                        || !event.portfolioCutoffs().isEmpty()
                        || event.statistics() != null;

        buf.putInt(MAGIC);
        buf.putByte((byte) event.product().ordinal());
        buf.putByte((byte) (hasRareTail ? FLAG_HAS_TAIL : 0));
        buf.putLong(event.exportSequence());
        buf.putLong(event.clusterPosition());
        buf.putLong(event.occurredAt());

        // 1. orderChanges
        List<RealtimeFrame> frames = event.orderChanges();
        buf.putInt(frames.size());
        for (RealtimeFrame f : frames) {
            buf.putByte((byte) f.productLine().ordinal());
            buf.putByte((byte) f.kind().ordinal());
            buf.putLong(f.snapshotId());
            buf.putLong(f.sequence());
            buf.putInt(f.ordinal());
            buf.putLong(f.timestamp());
            buf.putLong(f.userId());
            buf.putNullableString(f.instrumentId());
            buf.putNullableString(f.entityId());
            byte[] payload = f.payload();
            int len = payload == null ? 0 : payload.length;
            buf.putInt(len);
            if (len > 0) buf.putBytes(payload);
        }

        // 2. commandResults
        List<CommittedCommandResult> results = event.commandResults();
        buf.putInt(results.size());
        for (CommittedCommandResult r : results) {
            buf.putByte((byte) r.product().ordinal());
            buf.putLong(r.userId());
            buf.putLong(r.commandId().getMostSignificantBits());
            buf.putLong(r.commandId().getLeastSignificantBits());
            buf.putShort((short) r.commandType().ordinal());
            buf.putNullableString(r.clientOrderId());
            buf.putNullableString(r.instrumentId());
            buf.putByte((byte) r.status().ordinal());
            buf.putShort((short) r.code().ordinal());
            buf.putLong(r.appliedCommandCount());
            buf.putLong(r.clusterPosition());
            buf.putLong(r.occurredAt());
            List<CommittedCommandResult.CancelBatchItem> cancels = r.cancelResults();
            buf.putInt(cancels.size());
            for (var c : cancels) {
                buf.putInt(c.index());
                buf.putLong(c.orderId());
                buf.putByte((byte) (c.success() ? 1 : 0));
                buf.putNullableString(c.code());
            }
        }

        // 3. feeObservations
        List<CoreTradeFeeObservation> fees = event.feeObservations();
        buf.putInt(fees.size());
        for (CoreTradeFeeObservation fee : fees) {
            buf.putLong(fee.orderId());
            buf.putLong(fee.userId());
            buf.putNullableString(fee.instrumentId());
            buf.putNullableString(fee.asset());
            buf.putLong(fee.cumulativeFeeUnits());
            buf.putLong(fee.clusterPosition());
            buf.putLong(fee.occurredAt());
        }

        // 4. balanceFlows
        List<CommittedBalanceFlow> flows = event.balanceFlows();
        buf.putInt(flows.size());
        for (CommittedBalanceFlow flow : flows) {
            buf.putByte((byte) flow.product().ordinal());
            buf.putLong(flow.userId());
            UUID cmdId = flow.commandId();
            buf.putByte((byte) (cmdId != null ? 1 : 0));
            if (cmdId != null) {
                buf.putLong(cmdId.getMostSignificantBits());
                buf.putLong(cmdId.getLeastSignificantBits());
            }
            buf.putNullableString(flow.asset());
            buf.putNullableString(flow.amountUnits());
            buf.putNullableString(flow.balanceAfterUnits());
            buf.putLong(flow.clusterPosition());
            buf.putLong(flow.occurredAt());
            TransferFundsCommand t = flow.transfer();
            buf.putByte((byte) (t != null ? 1 : 0));
            if (t != null) {
                buf.putLong(t.transferId());
                buf.putByte((byte) t.sourceProductLine().ordinal());
                buf.putByte((byte) t.targetProductLine().ordinal());
                buf.putNullableString(t.sourceAccountType());
                buf.putNullableString(t.targetAccountType());
                buf.putNullableString(t.asset());
                buf.putLong(t.amountUnits());
                buf.putNullableString(t.referenceId());
                buf.putNullableString(t.reason());
                buf.putLong(t.sourceUserId());
                buf.putLong(t.targetUserId());
            }
        }

        // 5. Optional rare tail
        if (hasRareTail) {
            Objects.requireNonNull(rareTailEncoder, "rareTailEncoder is required for rare tail");
            byte[] tailBytes =
                    rareTailEncoder.apply(
                            new RareTail(
                                    event.algoChanges(),
                                    event.liquidationChanges(),
                                    event.fundingPages(),
                                    event.deliveryPages(),
                                    event.portfolioCutoffs(),
                                    event.statistics()));
            buf.putInt(tailBytes.length);
            buf.putBytes(tailBytes);
        }

        return buf.toByteArray();
    }

    public static CoreProjectionBatchEvent decode(
            byte[] bytes, Function<byte[], RareTail> rareTailDecoder) {
        if (!isBinary(bytes)) {
            throw new IllegalArgumentException("Not a valid SPB v1 binary projection payload");
        }
        ByteBuffer b = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN);
        b.getInt(); // magic
        ProductLine product = PRODUCT_LINES[b.get() & 0xFF];
        int flags = b.get() & 0xFF;
        long exportSequence = b.getLong();
        long clusterPosition = b.getLong();
        long occurredAt = b.getLong();

        int frameCount = b.getInt();
        List<RealtimeFrame> orderChanges =
                frameCount == 0 ? List.of() : new ArrayList<>(frameCount);
        for (int i = 0; i < frameCount; i++) {
            ProductLine fProduct = PRODUCT_LINES[b.get() & 0xFF];
            RealtimeFrame.Kind kind = FRAME_KINDS[b.get() & 0xFF];
            long snapshotId = b.getLong();
            long sequence = b.getLong();
            int ordinal = b.getInt();
            long timestamp = b.getLong();
            long userId = b.getLong();
            String instrumentId = getNullableString(b);
            String entityId = getNullableString(b);
            int payloadLen = b.getInt();
            byte[] payload = new byte[payloadLen];
            if (payloadLen > 0) b.get(payload);
            orderChanges.add(
                    new RealtimeFrame(
                            fProduct,
                            kind,
                            userId,
                            sequence,
                            ordinal,
                            timestamp,
                            snapshotId,
                            instrumentId,
                            entityId,
                            payload));
        }

        int resultCount = b.getInt();
        List<CommittedCommandResult> commandResults =
                resultCount == 0 ? List.of() : new ArrayList<>(resultCount);
        for (int i = 0; i < resultCount; i++) {
            ProductLine rProduct = PRODUCT_LINES[b.get() & 0xFF];
            long userId = b.getLong();
            UUID cmdId = new UUID(b.getLong(), b.getLong());
            CoreMessageType cmdType = MESSAGE_TYPES[b.getShort() & 0xFFFF];
            String clientOrderId = getNullableString(b);
            String instrumentId = getNullableString(b);
            ResponseStatus status = RESPONSE_STATUSES[b.get() & 0xFF];
            CoreResultCode code = RESULT_CODES[b.getShort() & 0xFFFF];
            long appliedCount = b.getLong();
            long rClusterPos = b.getLong();
            long rOccurredAt = b.getLong();
            int cancelCount = b.getInt();
            List<CommittedCommandResult.CancelBatchItem> cancels =
                    cancelCount == 0 ? List.of() : new ArrayList<>(cancelCount);
            for (int j = 0; j < cancelCount; j++) {
                int idx = b.getInt();
                long orderId = b.getLong();
                boolean success = b.get() != 0;
                String cCode = getNullableString(b);
                cancels.add(new CommittedCommandResult.CancelBatchItem(idx, orderId, success, cCode));
            }
            commandResults.add(
                    new CommittedCommandResult(
                            rProduct,
                            userId,
                            cmdId,
                            cmdType,
                            clientOrderId,
                            instrumentId,
                            status,
                            code,
                            appliedCount,
                            rClusterPos,
                            rOccurredAt,
                            cancels));
        }

        int feeCount = b.getInt();
        List<CoreTradeFeeObservation> fees = feeCount == 0 ? List.of() : new ArrayList<>(feeCount);
        for (int i = 0; i < feeCount; i++) {
            long orderId = b.getLong();
            long userId = b.getLong();
            String instrumentId = getNullableString(b);
            String asset = getNullableString(b);
            long cumFee = b.getLong();
            long fClusterPos = b.getLong();
            long fOccurredAt = b.getLong();
            fees.add(
                    new CoreTradeFeeObservation(
                            orderId, userId, instrumentId, asset, cumFee, fClusterPos, fOccurredAt));
        }

        int flowCount = b.getInt();
        List<CommittedBalanceFlow> flows = flowCount == 0 ? List.of() : new ArrayList<>(flowCount);
        for (int i = 0; i < flowCount; i++) {
            ProductLine bProduct = PRODUCT_LINES[b.get() & 0xFF];
            long userId = b.getLong();
            UUID cmdId = b.get() != 0 ? new UUID(b.getLong(), b.getLong()) : null;
            String asset = getNullableString(b);
            String amountUnits = getNullableString(b);
            String balanceAfterUnits = getNullableString(b);
            long bClusterPos = b.getLong();
            long bOccurredAt = b.getLong();
            TransferFundsCommand transfer = null;
            if (b.get() != 0) {
                long transferId = b.getLong();
                ProductLine srcP = PRODUCT_LINES[b.get() & 0xFF];
                ProductLine dstP = PRODUCT_LINES[b.get() & 0xFF];
                String srcAcc = getNullableString(b);
                String dstAcc = getNullableString(b);
                String tAsset = getNullableString(b);
                long tAmount = b.getLong();
                String refId = getNullableString(b);
                String reason = getNullableString(b);
                long srcUser = b.getLong();
                long dstUser = b.getLong();
                transfer =
                        new TransferFundsCommand(
                                transferId,
                                srcP,
                                dstP,
                                srcAcc,
                                dstAcc,
                                tAsset,
                                tAmount,
                                refId,
                                reason,
                                srcUser,
                                dstUser);
            }
            flows.add(
                    new CommittedBalanceFlow(
                            bProduct,
                            userId,
                            cmdId,
                            asset,
                            amountUnits,
                            balanceAfterUnits,
                            bClusterPos,
                            bOccurredAt,
                            transfer));
        }

        List<CoreAlgoOrderView> algoChanges = List.of();
        List<LiquidationChange> liquidationChanges = List.of();
        List<CommittedFundingPage> fundingPages = List.of();
        List<CommittedDeliveryPage> deliveryPages = List.of();
        List<CoreProjectionBatchEvent.PortfolioCutoffEvent> portfolioCutoffs = List.of();
        CoreProjectionBatchEvent.StatisticsEvent statistics = null;
        if ((flags & FLAG_HAS_TAIL) != 0) {
            Objects.requireNonNull(rareTailDecoder, "rareTailDecoder is required for rare tail");
            int tailLen = b.getInt();
            byte[] tailBytes = new byte[tailLen];
            b.get(tailBytes);
            RareTail tail = rareTailDecoder.apply(tailBytes);
            algoChanges = tail.algoChanges();
            liquidationChanges = tail.liquidationChanges();
            fundingPages = tail.fundingPages();
            deliveryPages = tail.deliveryPages();
            portfolioCutoffs = tail.portfolioCutoffs();
            statistics = tail.statistics();
        }

        return new CoreProjectionBatchEvent(
                product,
                exportSequence,
                clusterPosition,
                occurredAt,
                orderChanges,
                commandResults,
                algoChanges,
                flows,
                liquidationChanges,
                fees,
                fundingPages,
                deliveryPages,
                portfolioCutoffs,
                statistics);
    }

    private static String getNullableString(ByteBuffer b) {
        int len = b.getInt();
        if (len < 0) return null;
        if (len == 0) return "";
        byte[] utf8 = new byte[len];
        b.get(utf8);
        return new String(utf8, StandardCharsets.UTF_8);
    }
}
