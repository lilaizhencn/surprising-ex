package com.surprising.aeron.service.realtime;

import com.surprising.aeron.client.*;
import com.surprising.aeron.config.RealtimeConfiguration;
import com.surprising.aeron.model.CoreStateModels.CoreLeverageKey;
import com.surprising.aeron.model.CoreTriggerOrderState;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.risk.*;
import com.surprising.product.api.ProductLine;
import io.aeron.cluster.service.Cluster;
import java.util.*;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.experimental.Accessors;
import org.agrona.concurrent.ManyToOneConcurrentArrayQueue;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

/** Owner 交易状态与实时传输之间的边界，持有 outbox、发送/接收资源、请求队列、角色及已提交位置。 */
@Accessors(fluent = true, chain = false)
public final class TradingRealtimeBoundary implements AutoCloseable {
    private final RealtimeConfiguration configuration;
    private static final int REQUEST_CAPACITY = 256;
    private static final long SNAPSHOT_INTERVAL_NANOS =
            java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(10);
    private final ProductLine productLine;
    private RealtimeOutbox outbox;
    private AeronRealtimeSender sender;
    private AeronRealtimeReceiver controlReceiver;
    private TradingRealtimeBoundary.StateCapture capture;
    private final ManyToOneConcurrentArrayQueue<RealtimeFrame> requests =
            new ManyToOneConcurrentArrayQueue<>(REQUEST_CAPACITY);
    private boolean leader;
    private long committedPosition;
    private long nextSnapshotNanos;
    private boolean projectionEnabled;
    private java.util.function.Consumer<
                    com.surprising.aeron.protocol.export.CoreExportModels.LiquidationChange>
            projectionLiquidationObserver;

    public TradingRealtimeBoundary(ProductLine productLine) {
        this(productLine, RealtimeConfiguration.standalone());
    }

    public TradingRealtimeBoundary(ProductLine productLine, RealtimeConfiguration configuration) {
        this.configuration = java.util.Objects.requireNonNull(configuration);
        this.productLine =
                java.util.Objects.requireNonNull(productLine, "product line is required");
    }

    public void enableProjection(
            java.util.function.Consumer<
                            com.surprising.aeron.protocol.export.CoreExportModels.LiquidationChange>
                    liquidationObserver) {
        this.projectionEnabled = true;
        this.projectionLiquidationObserver = liquidationObserver;
    }

    public void start(Cluster.Role role, long logPosition, TradingCore state) {
        leader = role == Cluster.Role.LEADER;
        committedPosition = Math.max(0, logPosition);
        nextSnapshotNanos = 0;
        if ((configuration.channel().isEmpty() && !projectionEnabled) || outbox != null) return;
        try {
            outbox = new RealtimeOutbox(8192, 8 * 1024 * 1024);
            capture = state.attachRealtime(outbox);
            if (projectionEnabled && projectionLiquidationObserver != null) {
                capture.liquidationObserver(projectionLiquidationObserver);
            }
            if (configuration.channel().isEmpty()) {
                capture.orderProjectionOnly(true);
                return;
            }
            if (projectionEnabled) capture.enableProjectionMirror();
            sender =
                    new AeronRealtimeSender(
                            outbox,
                            configuration.directory(),
                            configuration.channel(),
                            configuration.stream());
            if (!configuration.controlChannel().isEmpty()) {
                controlReceiver =
                        new AeronRealtimeReceiver(
                                configuration.directory(),
                                configuration.controlChannel(),
                                configuration.controlStream(),
                                this::acceptRequest);
            }
        } catch (RuntimeException | Error failure) {
            try {
                close();
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void acceptRequest(RealtimeFrame frame) {
        boolean snapshotRequest =
                frame.userId() > 0 && frame.kind() == RealtimeFrame.Kind.SNAPSHOT_REQUEST;
        boolean bookRequest =
                frame.userId() == 0
                        && frame.kind() == RealtimeFrame.Kind.BOOK_REQUEST
                        && com.surprising.product.api.utils.InstrumentIds.valid(
                                frame.instrumentId());
        if (frame.productLine() == productLine
                && frame.snapshotId() > 0
                && frame.payloadLength() == 0
                && frame.ordinal() == 0
                && frame.sequence() == 0
                && (snapshotRequest || bookRequest)) {
            requests.offer(frame);
        }
    }

    public void beginCapture(TradingCore state, long position, long timestamp) {
        if (capture == null || !leader) return;
        try {
            capture.begin(position, timestamp, 0, state.realtimeExportSequence());
        } catch (RuntimeException failure) {
            capture.failed();
        }
    }

    public void commit(TradingCore state, long position) {
        committedPosition = position;
        if (capture != null) capture.commit(state.realtimeExportSequence());
    }

    public List<RealtimeFrame> commitAndDrainProjection(TradingCore state, long position) {
        committedPosition = position;
        if (capture == null) return List.of();
        capture.commit(state.realtimeExportSequence());
        if (sender != null) return capture.drainProjectionMirror();
        if (outbox == null) return List.of();
        var frames = new ArrayList<RealtimeFrame>();
        byte[] encoded;
        while ((encoded = outbox.poll()) != null) {
            var frame = RealtimeFrameCodec.decode(encoded);
            if (frame.kind() == RealtimeFrame.Kind.TRADE
                    || frame.kind() == RealtimeFrame.Kind.ORDER
                    || frame.kind() == RealtimeFrame.Kind.EXECUTION
                    || frame.kind() == RealtimeFrame.Kind.TRIGGER) {
                frames.add(frame);
            }
        }
        return frames.isEmpty() ? List.of() : List.copyOf(frames);
    }

    public void roleChange(Cluster.Role role) {
        leader = role == Cluster.Role.LEADER;
        if (capture != null) capture.abort();
    }

    public int poll(TradingCore state, long clusterTime, long nowNanos) {
        if (capture == null || !leader) return 0;
        int work = state.pollRealtimeSnapshot() + state.pollRealtimeBook();
        if (state.realtimeSnapshotPending()
                || state.realtimeBookPending()
                || nowNanos < nextSnapshotNanos) return work;
        RealtimeFrame request = requests.poll();
        if (request == null) return work;
        nextSnapshotNanos = nowNanos + SNAPSHOT_INTERVAL_NANOS;
        if (request.kind() == RealtimeFrame.Kind.BOOK_REQUEST) {
            state.captureRealtimeBook(request.instrumentId(), committedPosition, clusterTime);
        } else
            state.captureRealtimeSnapshot(
                    request.userId(), request.snapshotId(), committedPosition, clusterTime);
        return work + 1;
    }

    public void attach(
            RealtimeOutbox externalOutbox,
            TradingRealtimeBoundary.StateCapture externalCapture,
            TradingCore state) {
        outbox = java.util.Objects.requireNonNull(externalOutbox, "realtime outbox is required");
        capture = externalCapture == null ? state.attachRealtime(outbox) : externalCapture;
    }

    public void rebindState(TradingCore state) {
        if (outbox != null) capture = state.attachRealtime(outbox);
    }

    public boolean enabled() {
        return capture != null;
    }

    @Override
    public void close() {
        requests.clear();
        Throwable failure = null;
        try {
            if (controlReceiver != null) controlReceiver.close();
        } catch (RuntimeException | Error problem) {
            failure = problem;
        } finally {
            controlReceiver = null;
        }
        try {
            if (sender != null) sender.close();
        } catch (RuntimeException | Error problem) {
            if (failure == null) failure = problem;
            else if (failure != problem) failure.addSuppressed(problem);
        } finally {
            sender = null;
            capture = null;
            outbox = null;
            leader = false;
        }
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) throw runtime;
    }

    /** Owner 把已交接的业务发布值编码成实时帧的边界。只编码，不把可变账户对象交给发送线程。 */
    @RequiredArgsConstructor
    public static final class StateCapture {
        private final RealtimeOutbox outbox;
        private final ProductLine product;
        private final IdIndex identities;
        @Setter private boolean orderProjectionOnly;
        private ArrayList<RealtimeFrame> projectionMirror;

        void enableProjectionMirror() {
            if (projectionMirror == null) projectionMirror = new ArrayList<>(16);
        }

        List<RealtimeFrame> drainProjectionMirror() {
            if (projectionMirror == null || projectionMirror.isEmpty()) return List.of();
            var result = List.copyOf(projectionMirror);
            projectionMirror.clear();
            return result;
        }

        @Setter
        private java.util.function.Consumer<
                        com.surprising.aeron.protocol.export.CoreExportModels.LiquidationChange>
                liquidationObserver;

        public void liquidation(RiskScanner.LiquidationOrder value) {
            if (active() && value != null && liquidationObserver != null) {
                var order =
                        new com.surprising.aeron.protocol.export.CoreExportModels.LiquidationOrder(
                                value.liquidationId(),
                                value.userId(),
                                value.instrument().instrumentId(),
                                value.instrument().contractType().name(),
                                value.instrument().settleAsset(),
                                value.marginMode(),
                                value.positionSide(),
                                value.triggerPriceSequence(),
                                value.signedQuantitySteps(),
                                value.closeQuantitySteps(),
                                value.executionPriceTicks(),
                                value.liquidationFeeRatePpm(),
                                value.liquidationFeeUnits(),
                                value.status().name());
                liquidationObserver.accept(
                        new com.surprising.aeron.protocol.export.CoreExportModels.LiquidationChange(
                                order, sequence, timestamp));
            }
        }

        private long sequence, timestamp, snapshotId;
        private int ordinal;
        @Getter private long failures;
        private long exportSequence;
        private long previousExportSequence;

        public void begin(long position, long time, long snapshot) {
            begin(position, time, snapshot, 0);
        }

        public void begin(long position, long time, long snapshot, long previousExportSequence) {
            this.previousExportSequence = previousExportSequence;
            this.exportSequence = previousExportSequence;
            sequence = position;
            timestamp = time;
            snapshotId = snapshot;
            ordinal = 0;
            if (projectionMirror != null) projectionMirror.clear();
            outbox.begin();
            if (snapshot == 0) {
                outbox.stage(
                        RealtimeFrameCodec.encodeLongPayload(
                                product,
                                RealtimeFrame.Kind.COMMIT_BEGIN,
                                0,
                                sequence,
                                ordinal++,
                                timestamp,
                                snapshotId,
                                "",
                                "",
                                previousExportSequence));
            }
        }

        public boolean active() {
            return outbox.active();
        }

        public void commit(long exportSequence) {
            this.exportSequence = exportSequence;
            commit();
        }

        public void commit() {
            if (snapshotId == 0 && active()) {
                if (ordinal == 1 && exportSequence == previousExportSequence) {
                    abort();
                    return;
                }
                outbox.stage(
                        RealtimeFrameCodec.encodeLongPayload(
                                product,
                                RealtimeFrame.Kind.COMMIT_END,
                                0,
                                sequence,
                                ordinal++,
                                timestamp,
                                snapshotId,
                                "",
                                "",
                                exportSequence));
            }
            outbox.commit();
        }

        public void abort() {
            outbox.abort();
        }

        public void failed() {
            failures++;
            abort();
        }

        public void emit(
                RealtimeFrame.Kind kind,
                long userId,
                String instrumentId,
                String key,
                byte[] payload) {
            if (!active()) return;
            int currentOrdinal = ordinal++;
            outbox.stage(
                    RealtimeFrameCodec.encode(
                            product,
                            kind,
                            userId,
                            sequence,
                            currentOrdinal,
                            timestamp,
                            snapshotId,
                            instrumentId,
                            key,
                            payload));
            if (projectionMirror != null
                    && snapshotId == 0
                    && (kind == RealtimeFrame.Kind.TRADE
                            || kind == RealtimeFrame.Kind.ORDER
                            || kind == RealtimeFrame.Kind.EXECUTION
                            || kind == RealtimeFrame.Kind.TRIGGER)) {
                projectionMirror.add(
                        new RealtimeFrame(
                                product,
                                kind,
                                userId,
                                sequence,
                                currentOrdinal,
                                timestamp,
                                snapshotId,
                                instrumentId,
                                key,
                                payload));
            }
        }

        public void snapshot(
                long userId, TradingRealtimeBoundary.UserSnapshot snapshot, long exportSequence) {
            var rawBalances = snapshot.balances();
            var balances = new java.util.ArrayList<CoreBalanceView>(rawBalances.size());
            for (int i = 0; i < rawBalances.size(); i++) {
                var v = rawBalances.get(i);
                balances.add(
                        new CoreBalanceView(
                                identities.asset(v.assetId()), v.available(), v.locked()));
            }
            var rawReservations = snapshot.reservations();
            var reservations = new java.util.ArrayList<CoreReservationView>(rawReservations.size());
            for (int i = 0; i < rawReservations.size(); i++) {
                var v = rawReservations.get(i);
                reservations.add(
                        new CoreReservationView(
                                v.orderId(),
                                identities.instrumentId(v.symbolId()),
                                v.kind(),
                                identities.asset(v.assetId()),
                                v.totalReservedUnits(),
                                v.releasedUnits(),
                                v.consumedUnits(),
                                v.orderQuantitySteps()));
            }
            var rawPositions = snapshot.positions();
            var positions = new java.util.ArrayList<CorePositionView>(rawPositions.size());
            for (int i = 0; i < rawPositions.size(); i++) {
                var v = rawPositions.get(i);
                positions.add(
                        new CorePositionView(
                                identities.instrumentId(v.symbolId()),
                                identities.asset(v.assetId()),
                                v.marginMode(),
                                v.positionSide(),
                                v.signedQuantitySteps(),
                                v.entryPriceTicks(),
                                v.entryValueTicks(),
                                v.realizedPnlUnits(),
                                v.positionMarginUnits()));
            }
            var rawLeverages = snapshot.leverages();
            var leverages = new java.util.ArrayList<CoreLeverageView>(rawLeverages.size());
            for (int i = 0; i < rawLeverages.size(); i++) {
                var v = rawLeverages.get(i);
                leverages.add(
                        new CoreLeverageView(
                                v.key().instrumentId(), v.key().marginMode(), v.value()));
            }
            var u = snapshot.user();
            emit(RealtimeFrame.Kind.SNAPSHOT_BEGIN, userId, "", "", new byte[0]);
            user(
                    new CoreUserStateView(
                            product,
                            userId,
                            u == null ? 0 : u.revision(),
                            u == null ? CorePositionMode.ONE_WAY : u.positionMode(),
                            balances,
                            reservations,
                            positions,
                            leverages));
            snapshot.orders().forEach(this::order);
            snapshot.triggers().forEach(this::trigger);
            snapshot.risks().forEach(this::risk);
            outbox.stage(
                    RealtimeFrameCodec.encodeLongPayload(
                            product,
                            RealtimeFrame.Kind.SNAPSHOT_END,
                            userId,
                            sequence,
                            ordinal++,
                            timestamp,
                            snapshotId,
                            "",
                            "",
                            exportSequence));
        }

        public void user(CoreUserStateView view) {
            emit(
                    RealtimeFrame.Kind.USER,
                    view.userId(),
                    "",
                    "user",
                    CoreStateQueryCodec.encodeUserState(view));
        }

        public void balance(long userId, int assetId, long available, long locked) {
            if (orderProjectionOnly) return;
            if (!active()) return;
            try {
                String assetName = identities.asset(assetId);
                emit(
                        RealtimeFrame.Kind.BALANCE,
                        userId,
                        "",
                        assetName,
                        CoreStateQueryCodec.encodeSingleBalanceUserState(
                                product, userId, assetName, available, locked));
            } catch (RuntimeException failure) {
                failed();
            }
        }

        public void metadata(UserAccount u) {
            if (orderProjectionOnly) return;
            if (!active() || u == null) return;
            emit(
                    RealtimeFrame.Kind.METADATA,
                    u.userId(),
                    "",
                    "user",
                    CoreStateQueryCodec.encodeUserMetadataState(
                            product, u.userId(), u.revision(), u.positionMode()));
        }

        public void reservation(OrderFundsReservation r) {
            if (orderProjectionOnly) return;
            if (!active() || r == null) return;
            String instrumentId = identities.instrumentId(r.symbolId());
            String asset = identities.asset(r.assetId());
            emit(
                    RealtimeFrame.Kind.RESERVATION,
                    r.userId(),
                    instrumentId,
                    Long.toString(r.orderId()),
                    CoreStateQueryCodec.encodeSingleReservationUserState(
                            product,
                            r.userId(),
                            r.orderId(),
                            instrumentId,
                            r.kind(),
                            asset,
                            r.totalReservedUnits(),
                            r.releasedUnits(),
                            r.consumedUnits(),
                            r.orderQuantitySteps()));
        }

        public void leverage(CoreLeverageKey key, long value) {
            if (orderProjectionOnly) return;
            if (!active()) return;
            try {
                emit(
                        RealtimeFrame.Kind.LEVERAGE,
                        key.userId(),
                        key.instrumentId(),
                        key.instrumentId() + ":" + key.marginMode(),
                        CoreStateQueryCodec.encodeSingleLeverageUserState(
                                product,
                                key.userId(),
                                key.instrumentId(),
                                key.marginMode(),
                                value));
            } catch (RuntimeException failure) {
                failed();
            }
        }

        public void removedPosition(Position p) {
            if (orderProjectionOnly) return;
            if (!active() || p == null) return;
            String instrumentId = identities.instrumentId(p.symbolId());
            String asset = identities.asset(p.assetId());
            emit(
                    RealtimeFrame.Kind.POSITION,
                    p.userId(),
                    instrumentId,
                    instrumentId + ":" + p.positionSide(),
                    CoreStateQueryCodec.encodeSinglePositionUserState(
                            product,
                            p.userId(),
                            instrumentId,
                            asset,
                            p.marginMode(),
                            p.positionSide(),
                            0,
                            0,
                            0,
                            p.realizedPnlUnits(),
                            0));
        }

        public void position(Position p) {
            if (orderProjectionOnly) return;
            if (!active() || p == null) return;
            String instrumentId = identities.instrumentId(p.symbolId());
            String asset = identities.asset(p.assetId());
            emit(
                    RealtimeFrame.Kind.POSITION,
                    p.userId(),
                    instrumentId,
                    instrumentId + ":" + p.positionSide(),
                    CoreStateQueryCodec.encodeSinglePositionUserState(
                            product,
                            p.userId(),
                            instrumentId,
                            asset,
                            p.marginMode(),
                            p.positionSide(),
                            p.signedQuantitySteps(),
                            p.entryPriceTicks(),
                            p.entryValueTicks(),
                            p.realizedPnlUnits(),
                            p.positionMarginUnits()));
        }

        public void order(Order o) {
            if (!active() || o == null) return;
            try {
                CoreOrderStateView v =
                        new CoreOrderStateView(
                                o.orderId(),
                                o.productLine(),
                                o.userId(),
                                identities.instrumentId(o.symbolId()),
                                o.side(),
                                o.priceTicks(),
                                o.quantitySteps(),
                                o.executedQuantitySteps(),
                                o.remainingQuantitySteps(),
                                o.reduceOnly(),
                                o.marginMode(),
                                o.positionSide(),
                                o.orderType(),
                                o.timeInForce(),
                                o.postOnly(),
                                o.clientOrderId(),
                                o.commandId(),
                                o.makerFeeRatePpm(),
                                o.takerFeeRatePpm(),
                                o.cumulativeFeeUnits(),
                                o.executedValueHigh(),
                                o.executedValueLow(),
                                o.createdAtEpochMillis(),
                                o.updatedAtEpochMillis(),
                                o.clusterPosition(),
                                o.status().name(),
                                o.revision());
                order(v);
            } catch (RuntimeException failure) {
                failed();
            }
        }

        public void order(CoreOrderStateView o) {
            if (!active()) return;
            byte[] encoded =
                    RealtimeFrameCodec.encodeOrder(o, sequence, ordinal++, timestamp, snapshotId);
            outbox.stage(encoded);
            if (projectionMirror != null && snapshotId == 0)
                projectionMirror.add(RealtimeFrameCodec.decode(encoded));
        }

        public void trigger(CoreTriggerOrderState t) {
            if (!active() || t == null) return;
            emit(
                    RealtimeFrame.Kind.TRIGGER,
                    t.userId(),
                    t.instrumentId(),
                    Long.toString(t.triggerOrderId()),
                    CoreTriggerOrderCodec.encodeList(List.of(t.view())));
        }

        public void trade(
                Order taker,
                long matcherSequence,
                int fillIndex,
                long price,
                long quantity,
                long makerOrderId,
                long makerUserId) {
            if (!active() || taker == null) return;
            trade(
                    taker.userId(),
                    taker.orderId(),
                    taker.symbolId(),
                    taker.side(),
                    matcherSequence,
                    fillIndex,
                    price,
                    quantity,
                    makerOrderId,
                    makerUserId);
        }

        public void trade(
                long takerUserId,
                long takerOrderId,
                int takerSymbolId,
                CoreOrderSide takerSide,
                long matcherSequence,
                int fillIndex,
                long price,
                long quantity,
                long makerOrderId,
                long makerUserId) {
            if (!active()
                    || takerUserId <= 0
                    || takerOrderId <= 0
                    || takerSymbolId < 0
                    || takerSide == null) return;
            // 由产品线、原日志位置、Matcher 序号、taker 订单及成交下标组合的确定性成交实体 ID。
            String id =
                    product
                            + ":"
                            + sequence
                            + ":"
                            + matcherSequence
                            + ":"
                            + takerOrderId
                            + ":"
                            + fillIndex;
            String instrumentId = identities.instrumentId(takerSymbolId);
            byte[] encodedTrade =
                    RealtimeFrameCodec.encodeTradePayload(
                            product,
                            sequence,
                            ordinal++,
                            timestamp,
                            snapshotId,
                            instrumentId,
                            id,
                            price,
                            quantity,
                            matcherSequence,
                            (byte) takerSide.ordinal());
            outbox.stage(encodedTrade);
            if (projectionMirror != null && snapshotId == 0)
                projectionMirror.add(RealtimeFrameCodec.decode(encodedTrade));
            execution(
                    takerUserId, takerOrderId, instrumentId, id, price, quantity, takerSide, false);
            execution(
                    makerUserId,
                    makerOrderId,
                    instrumentId,
                    id,
                    price,
                    quantity,
                    takerSide == CoreOrderSide.BUY ? CoreOrderSide.SELL : CoreOrderSide.BUY,
                    true);
        }

        private void execution(
                long user,
                long order,
                String instrumentId,
                String id,
                long price,
                long quantity,
                CoreOrderSide side,
                boolean maker) {
            byte[] encodedExecution =
                    RealtimeFrameCodec.encodeExecutionPayload(
                            product,
                            user,
                            sequence,
                            ordinal++,
                            timestamp,
                            snapshotId,
                            instrumentId,
                            id,
                            order,
                            price,
                            quantity,
                            (byte) side.ordinal(),
                            maker);
            outbox.stage(encodedExecution);
            if (projectionMirror != null && snapshotId == 0) {
                projectionMirror.add(RealtimeFrameCodec.decode(encodedExecution));
            }
        }

        public void risk(RiskMarginCalculator.Snapshot risk) {
            if (orderProjectionOnly) return;
            if (!active() || risk == null) return;
            String instrumentId = identities.instrumentId(risk.symbolId());
            outbox.stage(
                    RealtimeFrameCodec.encodeRiskPayload(
                            product,
                            risk.userId(),
                            sequence,
                            ordinal++,
                            timestamp,
                            snapshotId,
                            instrumentId,
                            instrumentId + ":" + risk.positionSide(),
                            risk.priceSequence(),
                            risk.equityUnits(),
                            risk.unrealizedPnlUnits(),
                            risk.maintenanceMarginUnits(),
                            risk.marginRatioPpm(),
                            (byte) risk.positionSide().ordinal(),
                            (byte) risk.status().ordinal()));
        }
    }

    /** 在所属账户 Lane 的 FIFO 读取边界捕获一个用户的实时快照。 */
    public record UserSnapshot(
            UserAccount user,
            List<BalanceValue> balances,
            List<OrderFundsReservation> reservations,
            List<Position> positions,
            List<Order> orders,
            List<CoreTriggerOrderState> triggers,
            List<LeverageValue> leverages,
            List<RiskMarginCalculator.Snapshot> risks) {
        /** 只保存资产内部编号、可用和冻结数字的余额发布值，不持有可变余额对象。 */
        public record BalanceValue(int assetId, long available, long locked) {}

        /** 用户标的保证金模式键及其当时杠杆值。 */
        public record LeverageValue(CoreLeverageKey key, long value) {}

        public static UserSnapshot capture(AccountPartition lane, long userId) {
            lane.assertOwner();
            var balances = lane.userBalances(userId);
            var orderIds = lane.activeOrderIds(userId);
            var reservationIds = lane.reservationIds(userId);
            var positionKeys = lane.positionKeys(userId);
            var triggerIds = lane.triggerIds(userId);
            var leverageKeys = lane.leverageKeys(userId);
            long count =
                    (balances == null ? 0 : balances.size())
                            + size(orderIds)
                            + size(reservationIds)
                            + size(positionKeys)
                            + size(triggerIds)
                            + (leverageKeys == null ? 0 : leverageKeys.size());
            CoreGuards.rejectIf(count > 4096, "realtime user snapshot exceeds entity capacity");
            var b = new ArrayList<BalanceValue>();
            if (balances != null)
                balances.forEachValue(v ->
                        b.add(new BalanceValue(v.assetId(), v.availableUnits(), v.lockedUnits())));
            var o = new ArrayList<Order>();
            if (orderIds != null)
                orderIds.forEachLong(id -> {
                    var v = lane.order(id);
                    if (v != null && !v.status().terminal()) o.add(v.publicationValue());
                });
            var re = new ArrayList<OrderFundsReservation>();
            if (reservationIds != null)
                reservationIds.forEachLong(id -> {
                    var v = lane.reservation(id);
                    if (v != null) re.add(v.publicationValue());
                });
            var p = new ArrayList<Position>();
            if (positionKeys != null)
                positionKeys.forEach(id -> {
                    var v = lane.position(id);
                    if (v != null) p.add(v.publicationValue());
                });
            var risk = new ArrayList<RiskMarginCalculator.Snapshot>();
            if (positionKeys != null)
                positionKeys.forEach(id -> {
                    var v = lane.riskSnapshot(id);
                    if (v != null) risk.add(v);
                });
            var t = new ArrayList<CoreTriggerOrderState>();
            if (triggerIds != null)
                triggerIds.forEach(id -> {
                    var v = lane.triggerOrder(id);
                    if (v != null && v.status().open()) t.add(v);
                });
            var l = new ArrayList<LeverageValue>();
            if (leverageKeys != null)
                leverageKeys.forEach(k -> l.add(new LeverageValue(k, lane.leverage(k))));
            return new UserSnapshot(
                    lane.user(userId) == null ? null : lane.user(userId).publicationValue(),
                    List.copyOf(b),
                    List.copyOf(re),
                    List.copyOf(p),
                    List.copyOf(o),
                    List.copyOf(t),
                    List.copyOf(l),
                    List.copyOf(risk));
        }

        private static long size(LongHashSet values) {
            return values == null ? 0 : values.size();
        }

        private static long size(org.agrona.collections.LongHashSet values) {
            return values == null ? 0 : values.size();
        }
    }
}
