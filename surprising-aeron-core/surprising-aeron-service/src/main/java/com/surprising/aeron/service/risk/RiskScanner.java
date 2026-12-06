package com.surprising.aeron.service.risk;

import com.surprising.aeron.model.CoreLiquidationState;
import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.core.index.PositionUserIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.support.math.*;
import com.surprising.instrument.api.math.PerpetualContractMath;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import org.eclipse.collections.impl.list.mutable.primitive.LongArrayList;

public final class RiskScanner {
    private final AccountBook accountBook;
    private final IdIndex identities;
    private final PositionUserIndex positionUsers;
    private int budget;
    private int remaining;
    private final RiskLaneProgress[] inputs;
    private final Page[] results;
    private final int[] allocations;
    private final org.eclipse.collections.impl.list.mutable.primitive.LongArrayList[] userPages;
    private int sliceBudget;
    private RiskScanner.State initial;
    private CoreInstrument instrument;
    private MarkPrice mark;
    private int settleAssetId;
    private long laneMask, creationMask, nextLiquidationId;
    private int nextLane, work;
    private int phase;

    public RiskScanner(
            int maxWork,
            PositionUserIndex positionUsers,
            AccountBook accountBook,
            IdIndex identities) {
        if (maxWork <= 0
                || maxWork > 4096
                || positionUsers == null
                || accountBook == null
                || identities == null)
            throw new IllegalArgumentException("invalid risk scan budget");
        accountBook.assertOwner();
        this.accountBook = accountBook;
        this.identities = identities;
        this.positionUsers = positionUsers;
        int lanes = accountBook.topology().accountLaneCount();
        inputs = new RiskLaneProgress[lanes];
        results = new Page[lanes];
        allocations = new int[lanes];
        userPages = new org.eclipse.collections.impl.list.mutable.primitive.LongArrayList[lanes];
        for (int lane = 0; lane < lanes; lane++)
            userPages[lane] =
                    new org.eclipse.collections.impl.list.mutable.primitive.LongArrayList(9);
        resetForCommand(maxWork);
    }

    public void resetForCommand(int maxWork) {
        accountBook.assertOwner();
        CoreGuards.rejectIf(maxWork <= 0 || maxWork > 4096, "invalid risk scan budget");
        // 直接命令槽由 Owner 串行复用。
        // 续步失败且 Lane 工作已回滚后， 这里可能仍停在阶段 1 或 2。
        // 下一命令重置时必须丢弃旧页和旧输入。
        budget =
                accountBook.riskScanControl().enabled()
                        ? Math.min(
                                maxWork,
                                adaptiveBudget(
                                        accountBook.riskScanControl().scanBatchSize(),
                                        accountBook.incompleteRiskScanCount()))
                        : 0;
        remaining = budget;
        initial = null;
        instrument = null;
        mark = null;
        settleAssetId = 0;
        laneMask = creationMask = nextLiquidationId = 0;
        nextLane = work = 0;
        phase = 0;
    }

    public static int adaptiveBudget(int minimum, int pendingInstruments) {
        CoreGuards.rejectIf(
                minimum < 1 || minimum > 4096 || pendingInstruments < 0,
                "invalid adaptive risk scan budget");
        return (int) Math.min(4096L, Math.max(minimum, pendingInstruments * 8L));
    }

    public boolean poll() {
        accountBook.assertOwner();
        if (phase == 3) return true;
        if (phase == 0) {
            RiskScanner.State selected =
                    remaining == 0 ? null : accountBook.firstRiskIncompleteScan();
            if (selected == null) {
                phase = 3;
                return true;
            }
            prepare(selected, Math.min(8, remaining));
            accountBook.publishRiskPositionInputs();
            prepareRoutes();
            if (laneMask != 0)
                accountBook.dispatchRiskLanes(
                        laneMask,
                        lane ->
                                scan(
                                        accountBook,
                                        lane,
                                        inputs[lane],
                                        userPages[lane],
                                        instrument,
                                        mark,
                                        settleAssetId,
                                        initial.symbolId(),
                                        allocations[lane],
                                        identities));
            phase = 1;
        }
        if (laneMask != 0 && !accountBook.pollControlLanes()) return false;
        if (phase == 1) {
            for (int lane = 0; lane < inputs.length; lane++)
                if ((laneMask & (1L << lane)) != 0)
                    results[lane] = (Page) accountBook.controlLaneResult(lane);
            assignLiquidationIds();
            if (creationMask != 0) {
                accountBook.dispatchRiskLanes(
                        creationMask,
                        lane -> {
                            results[lane].creations().apply(accountBook);
                            return null;
                        });
                phase = 2;
                return false;
            }
        }
        finish();
        accountBook.setMetadata(
                accountBook.productLine(), Math.incrementExact(accountBook.revision()));
        remaining -= work;
        phase = remaining == 0 || accountBook.firstRiskIncompleteScan() == null ? 3 : 0;
        return phase == 3;
    }

    public int completedWork() {
        return budget - remaining;
    }

    private void prepare(RiskScanner.State selected, int sliceBudget) {
        initial = selected;
        CoreGuards.rejectStateIf(
                initial == null || initial.riskComplete() || sliceBudget <= 0,
                "risk scan is not pending");
        instrument = accountBook.instrument(identities.instrumentId(initial.symbolId()));
        mark = accountBook.markPrice(initial.symbolId());
        CoreGuards.rejectStateIf(
                instrument == null
                        || mark == null
                        || mark.priceSequence() != initial.priceSequence(),
                "risk scan input is missing");
        settleAssetId = identities.assetId(instrument.settleAsset());
        this.sliceBudget = sliceBudget;
    }

    private void prepareRoutes() {
        List<RiskLaneProgress> cursors = initial.laneProgress();
        CoreGuards.rejectStateIf(
                !cursors.isEmpty() && cursors.size() != inputs.length,
                "risk scan Lane topology differs");
        laneMask = creationMask = 0;
        work = 0;
        int participants = 0;
        for (int lane = 0; lane < inputs.length; lane++) {
            RiskLaneProgress cursor =
                    cursors.isEmpty()
                            ? new RiskLaneProgress(
                                    0, initial.riskComplete(), 0, 0, "-", 0, 0, 0, 0, 0)
                            : cursors.get(lane);
            var page = userPages[lane];
            page.clear();
            long next =
                    positionUsers.higherUserId(
                            instrument.instrumentId(), lane, cursor.lastUserId());
            for (int count = 0; next != 0 && count <= sliceBudget; count++) {
                page.add(next);
                next = positionUsers.higherUserId(instrument.instrumentId(), lane, next);
            }
            if (!cursor.complete() && cursor.userId() == 0 && page.isEmpty())
                cursor = new RiskLaneProgress(cursor.lastUserId(), true, 0, 0, "-", 0, 0, 0, 0, 0);
            inputs[lane] = cursor;
            results[lane] = null;
            allocations[lane] = 0;
            if (!cursor.complete()) participants++;
        }
        if (participants == 0) {
            nextLane = initial.accountLaneId();
            return;
        }
        int selectedCount = Math.min(participants, sliceBudget);
        int assigned = 0;
        nextLane = initial.accountLaneId();
        for (int offset = 0; offset < inputs.length && assigned < selectedCount; offset++) {
            int lane = (initial.accountLaneId() + offset) % inputs.length;
            if (inputs[lane].complete()) continue;
            allocations[lane] =
                    sliceBudget / selectedCount + (assigned < sliceBudget % selectedCount ? 1 : 0);
            laneMask |= 1L << lane;
            nextLane = (lane + 1) % inputs.length;
            assigned++;
        }
    }

    private void assignLiquidationIds() {
        nextLiquidationId = accountBook.nextLiquidationId();
        if (laneMask == 0) work = 1;
        for (int lane = 0; lane < results.length; lane++) {
            if ((laneMask & (1L << lane)) == 0) continue;
            Page result = results[lane];
            work += Math.max(1, result.workUnits());
            if (result.creations().size() == 0) continue;
            nextLiquidationId = result.creations().assign(nextLiquidationId);
            creationMask |= 1L << lane;
        }
    }

    private void finish() {
        List<RiskLaneProgress> cursors = new ArrayList<>(inputs.length);
        boolean complete = true;
        for (int lane = 0; lane < inputs.length; lane++) {
            Page page = results[lane];
            RiskLaneProgress cursor = page == null ? inputs[lane] : page.progress();
            cursors.add(cursor);
            complete &= cursor.complete();
        }
        if (nextLiquidationId != accountBook.nextLiquidationId())
            accountBook.setNextLiquidationId(nextLiquidationId);
        if (complete) nextLane = inputs.length - 1;
        if (!complete)
            while (cursors.get(nextLane).complete()) nextLane = (nextLane + 1) % inputs.length;
        long scheduledRevision = Math.incrementExact(accountBook.revision());
        RiskScanner.State next;
        if (complete && initial.scanStartPriceSequence() != initial.priceSequence()) {
            next =
                    new RiskScanner.State(
                            initial.symbolId(),
                            0,
                            initial.priceSequence(),
                            initial.priceSequence(),
                            false,
                            initial.triggerComplete(),
                            initial.triggerPhase(),
                            initial.triggerPriceCursor(),
                            initial.triggerOrderCursor(),
                            initial.triggerUpperId(),
                            initial.triggerMarkPriceTicks(),
                            initial.triggerGeneratedAtEpochMillis(),
                            0,
                            0,
                            scheduledRevision,
                            List.of());
        } else {
            next =
                    new RiskScanner.State(
                            initial.symbolId(),
                            nextLane,
                            initial.priceSequence(),
                            initial.scanStartPriceSequence(),
                            complete,
                            initial.triggerComplete(),
                            initial.triggerPhase(),
                            initial.triggerPriceCursor(),
                            initial.triggerOrderCursor(),
                            initial.triggerUpperId(),
                            initial.triggerMarkPriceTicks(),
                            initial.triggerGeneratedAtEpochMillis(),
                            initial.triggerOcoOrderId(),
                            initial.triggerOcoCursor(),
                            scheduledRevision,
                            cursors);
        }
        accountBook.putRiskScan(next);
    }

    static Page scan(
            AccountBook accountBook,
            int laneId,
            RiskLaneProgress initial,
            LongArrayList indexedUserIds,
            CoreInstrument changedInstrument,
            MarkPrice changedMark,
            int settleAssetId,
            int changedSymbolId,
            int maxWork,
            IdIndex identities) {
        RiskScanner.LiquidationBatch creations = accountBook.riskLiquidationBatch(maxWork);
        RiskLaneProgress progress = initial;
        int remaining = maxWork;
        long userRevision = initial.userRevision();
        long expectedMarketRevision = initial.marketRevision();
        while (remaining > 0) {
            UserAccount user =
                    progress.userId() == 0
                            ? nextUser(accountBook, indexedUserIds, progress.lastUserId())
                            : accountBook.user(progress.userId());
            if (user == null) return finishPage(progress, maxWork - remaining, true, creations);
            if (progress.userId() == 0
                    || user.revision() != userRevision
                    || expectedMarketRevision != accountBook.marketRevision()) {
                progress =
                        new RiskLaneProgress(
                                progress.lastUserId(),
                                false,
                                user.userId(),
                                0,
                                "-",
                                0,
                                0,
                                0,
                                0,
                                0,
                                user.revision(),
                                accountBook.marketRevision());
            }
            userRevision = user.revision();
            expectedMarketRevision = accountBook.marketRevision();
            UserPage page =
                    processUser(
                            accountBook,
                            laneId,
                            progress,
                            user,
                            changedInstrument,
                            changedMark,
                            settleAssetId,
                            changedSymbolId,
                            remaining,
                            creations,
                            identities);
            progress = page.progress();
            int consumed = Math.max(1, page.workUnits());
            remaining -= consumed;
        }
        boolean complete =
                progress.userId() == 0
                        && nextUser(accountBook, indexedUserIds, progress.lastUserId()) == null;
        return finishPage(progress, maxWork - remaining, complete, creations);
    }

    private static UserPage processUser(
            AccountBook accountBook,
            int laneId,
            RiskLaneProgress scan,
            UserAccount user,
            CoreInstrument changedInstrument,
            MarkPrice changedMark,
            int settleAssetId,
            int changedSymbolId,
            int maxWork,
            RiskScanner.LiquidationBatch creations,
            IdIndex identities) {
        int phase = scan.phase();
        String positionCursor = scan.positionCursor();
        long reservationCursor = scan.reservationCursor();
        long unrealized = scan.unrealizedPnlUnits();
        long maintenance = scan.maintenanceMarginUnits();
        long isolatedMargin = scan.isolatedMarginUnits();
        long isolatedReservation = scan.isolatedReservationUnits();
        long wallet = Long.MIN_VALUE;
        PositionRiskScratch positionRisk = accountBook.accountLane(laneId).positionRiskScratch();
        // 同一条常驻 Lane 线程可能在旧扫描失效后继续处理新价格。
        // 把小型行情缓存绑定到当前市场修订，避免继续使用旧标记价。
        positionRisk.scanMarketRevision = accountBook.marketRevision();
        int work = 0;
        while (work < maxWork) {
            if (phase == 0) {
                long positionIdentity =
                        accountBook.nextRiskPositionKey(user.userId(), positionCursor, identities);
                if (positionIdentity == 0) {
                    phase = 1;
                    positionCursor = "-";
                    continue;
                }
                positionCursor = identities.positionKey(user.userId(), positionIdentity);
                Position position = accountBook.position(positionIdentity);
                work++;
                if (position.signedQuantitySteps() == 0) continue;
                if (position.marginMode() == CoreMarginMode.ISOLATED) {
                    if (position.assetId() == settleAssetId) {
                        isolatedMargin =
                                Math.addExact(isolatedMargin, position.positionMarginUnits());
                    }
                    if (position.symbolId() == changedSymbolId) {
                        updateIsolated(
                                accountBook,
                                user.userId(),
                                positionCursor,
                                position,
                                changedInstrument,
                                changedMark,
                                creations,
                                identities);
                    }
                    continue;
                }
                if (position.assetId() != settleAssetId) continue;
                if (!risk(accountBook, position, identities, positionRisk)) continue;
                unrealized = Math.addExact(unrealized, positionRisk.equityDelta);
                maintenance = Math.addExact(maintenance, positionRisk.maintenance);
                continue;
            }
            if (phase == 1) {
                OrderFundsReservation reservation =
                        nextReservation(accountBook, user.userId(), reservationCursor);
                if (reservation == null) {
                    if (maintenance == 0) {
                        return new UserPage(
                                new RiskLaneProgress(
                                        user.userId(), false, 0, 0, "-", 0, 0, 0, 0, 0),
                                work);
                    }
                    phase = 2;
                    positionCursor = "-";
                    continue;
                }
                reservationCursor = reservation.orderId();
                work++;
                Order order = accountBook.order(reservation.orderId());
                if (order != null
                        && order.marginMode() == CoreMarginMode.ISOLATED
                        && reservation.assetId() == settleAssetId) {
                    isolatedReservation =
                            Math.addExact(isolatedReservation, reservation.reservedUnits());
                }
                continue;
            }
            long positionIdentity =
                    accountBook.nextRiskPositionKey(user.userId(), positionCursor, identities);
            if (positionIdentity == 0) {
                return new UserPage(
                        new RiskLaneProgress(user.userId(), false, 0, 0, "-", 0, 0, 0, 0, 0), work);
            }
            positionCursor = identities.positionKey(user.userId(), positionIdentity);
            Position position = accountBook.position(positionIdentity);
            work++;
            if (position.signedQuantitySteps() == 0
                    || position.marginMode() != CoreMarginMode.CROSS
                    || position.assetId() != settleAssetId) continue;
            if (!risk(accountBook, position, identities, positionRisk)) continue;
            if (wallet == Long.MIN_VALUE) {
                AccountBalance balance = accountBook.balance(user.userId(), settleAssetId);
                long total =
                        balance == null
                                ? 0
                                : Math.addExact(balance.availableUnits(), balance.lockedUnits());
                wallet =
                        Math.subtractExact(
                                Math.subtractExact(total, isolatedMargin), isolatedReservation);
                CoreGuards.rejectStateIf(wallet < 0, "isolated margin exceeds wallet balance");
            }
            long equity = Math.addExact(wallet, unrealized);
            long ratio = riskRatio(maintenance, equity);
            putRiskAndLiquidation(
                    accountBook,
                    user.userId(),
                    positionCursor,
                    position,
                    positionRisk.instrument,
                    positionRisk.priceSequence,
                    equity,
                    positionRisk.unrealized,
                    positionRisk.maintenance,
                    ratio,
                    creations,
                    identities);
        }
        return new UserPage(
                new RiskLaneProgress(
                        scan.lastUserId(),
                        false,
                        user.userId(),
                        phase,
                        positionCursor,
                        reservationCursor,
                        unrealized,
                        maintenance,
                        isolatedMargin,
                        isolatedReservation,
                        scan.userRevision(),
                        scan.marketRevision()),
                work);
    }

    private static void updateIsolated(
            AccountBook accountBook,
            long userId,
            String positionKey,
            Position position,
            CoreInstrument instrument,
            MarkPrice mark,
            RiskScanner.LiquidationBatch creations,
            IdIndex identities) {
        long unrealized =
                PerpetualContractMath.unrealizedPnlUnits(
                        instrument.contractType(),
                        position.signedQuantitySteps(),
                        position.entryPriceTicks(),
                        mark.markPriceTicks(),
                        instrument.notionalMultiplierUnits(),
                        instrument.priceTickUnits(),
                        instrument.settleScaleUnits());
        long maintenance =
                CoreContractMath.maintenanceMarginUnits(
                        instrument,
                        position.signedQuantitySteps(),
                        mark.markPriceTicks(),
                        mark.indexPriceTicks(),
                        mark.forwardPriceTicks());
        long equityDelta =
                instrument.contractType().isOption()
                        ? OptionContractMath.optionMarketValueUnits(
                                instrument, position.signedQuantitySteps(), mark.markPriceTicks())
                        : unrealized;
        long equity = Math.addExact(position.positionMarginUnits(), equityDelta);
        long ratio = riskRatio(maintenance, equity);
        putRiskAndLiquidation(
                accountBook,
                userId,
                positionKey,
                position,
                instrument,
                mark.priceSequence(),
                equity,
                unrealized,
                maintenance,
                ratio,
                creations,
                identities);
    }

    private static void putRiskAndLiquidation(
            AccountBook accountBook,
            long userId,
            String positionKey,
            Position position,
            CoreInstrument instrument,
            long priceSequence,
            long equity,
            long unrealized,
            long maintenance,
            long ratio,
            RiskScanner.LiquidationBatch creations,
            IdIndex identities) {
        CoreRiskStatus status = CoreRiskStatus.of(ratio);
        int symbolId = position.symbolId();
        long riskKey = identities.preparedPositionKey(userId, positionKey);
        RiskMarginCalculator.Snapshot previousSnapshot = accountBook.riskSnapshot(riskKey);
        if (previousSnapshot == null
                || previousSnapshot.priceSequence() != priceSequence
                || previousSnapshot.equityUnits() != equity
                || previousSnapshot.unrealizedPnlUnits() != unrealized
                || previousSnapshot.maintenanceMarginUnits() != maintenance
                || previousSnapshot.marginRatioPpm() != ratio
                || previousSnapshot.positionSide() != position.positionSide()) {
            accountBook.putRiskSnapshot(
                    riskKey,
                    new RiskMarginCalculator.Snapshot(
                            userId,
                            symbolId,
                            position.positionSide(),
                            priceSequence,
                            equity,
                            unrealized,
                            maintenance,
                            ratio));
        }
        if (instrument.maintenance().mode()
                        == com.surprising.aeron.protocol.CoreProtocolModels
                                .CoreInstrumentMaintenance.Mode.SETTLEMENT
                || instrument.maintenance().mode()
                        == com.surprising.aeron.protocol.CoreProtocolModels
                                .CoreInstrumentMaintenance.Mode.CLOSED) {
            return;
        }
        RiskScanner.LiquidationOrder active =
                accountBook.activeLiquidation(userId, symbolId, position.positionSide());
        if (status != CoreRiskStatus.LIQUIDATION
                || !RiskMarginCalculator.canLiquidate(
                        instrument.contractType(), position.signedQuantitySteps())) {
            if (active != null && active.status() == CoreLiquidationState.Status.PLANNED) {
                accountBook.replaceLiquidation(
                        new RiskScanner.LiquidationOrder(
                                active.liquidationId(),
                                active.userId(),
                                active.symbolId(),
                                active.marginMode(),
                                active.positionSide(),
                                active.instrument(),
                                active.triggerPriceSequence(),
                                active.signedQuantitySteps(),
                                active.closeQuantitySteps(),
                                0,
                                0,
                                0,
                                0,
                                CoreLiquidationState.Status.CANCELED,
                                0));
            }
            return;
        }
        if (active != null) {
            if (active.status() == CoreLiquidationState.Status.PLANNED) {
                long quantity = position.signedQuantitySteps();
                if (active.userId() != userId
                        || active.symbolId() != symbolId
                        || active.marginMode() != position.marginMode()
                        || active.positionSide() != position.positionSide()
                        || active.instrument() != instrument
                        || active.triggerPriceSequence() != priceSequence
                        || active.signedQuantitySteps() != quantity
                        || active.closeQuantitySteps() != Math.absExact(quantity)) {
                    accountBook.replaceLiquidation(
                            new RiskScanner.LiquidationOrder(
                                    active.liquidationId(),
                                    userId,
                                    symbolId,
                                    position.marginMode(),
                                    position.positionSide(),
                                    instrument,
                                    priceSequence,
                                    quantity,
                                    Math.absExact(quantity),
                                    0,
                                    0,
                                    0,
                                    0,
                                    CoreLiquidationState.Status.PLANNED,
                                    0));
                }
            }
            return;
        }
        creations.add(position, priceSequence);
    }

    private static boolean risk(
            AccountBook accountBook,
            Position position,
            IdIndex identities,
            PositionRiskScratch result) {
        int symbolId = position.symbolId();
        CoreInstrument instrument = result.instrument;
        MarkPrice mark = result.mark;
        if (instrument == null
                || mark == null
                || result.symbolId != symbolId
                || instrument != position.instrument()
                || result.marketRevision != result.scanMarketRevision
                || result.accountBook != accountBook) {
            instrument = accountBook.instrument(identities.instrumentId(symbolId));
            mark = accountBook.markPrice(symbolId);
            result.symbolId = symbolId;
            result.instrument = instrument;
            result.mark = mark;
            result.marketRevision = result.scanMarketRevision;
            result.accountBook = accountBook;
        }
        if (instrument == null || mark == null) return false;
        long unrealized =
                PerpetualContractMath.unrealizedPnlUnits(
                        instrument.contractType(),
                        position.signedQuantitySteps(),
                        position.entryPriceTicks(),
                        mark.markPriceTicks(),
                        instrument.notionalMultiplierUnits(),
                        instrument.priceTickUnits(),
                        instrument.settleScaleUnits());
        result.instrument = instrument;
        result.priceSequence = mark.priceSequence();
        result.unrealized = unrealized;
        result.equityDelta =
                instrument.contractType().isOption()
                        ? OptionContractMath.optionMarketValueUnits(
                                instrument, position.signedQuantitySteps(), mark.markPriceTicks())
                        : unrealized;
        result.maintenance =
                CoreContractMath.maintenanceMarginUnits(
                        instrument,
                        position.signedQuantitySteps(),
                        mark.markPriceTicks(),
                        mark.indexPriceTicks(),
                        mark.forwardPriceTicks());
        return true;
    }

    private static long riskRatio(long maintenance, long equity) {
        if (maintenance <= 0) return 0;
        if (equity <= 0) return Long.MAX_VALUE;
        try {
            return Math.multiplyExact(maintenance, 1_000_000L) / equity;
        } catch (ArithmeticException exception) {
            return Long.MAX_VALUE;
        }
    }

    private static UserAccount nextUser(AccountBook accountBook, LongArrayList users, long cursor) {
        int slot = users.binarySearch(cursor);
        slot = slot >= 0 ? slot + 1 : -slot - 1;
        return slot == users.size() ? null : accountBook.user(users.get(slot));
    }

    private static OrderFundsReservation nextReservation(
            AccountBook accountBook, long userId, long cursor) {
        long id = accountBook.nextRiskReservationId(userId, cursor);
        return id == 0 ? null : accountBook.reservation(id);
    }

    /** 一个账户 Lane 复用的单持仓估值暂存区，处理下一持仓时覆盖。只缓存当前币对的配置和行情，跨市场修订或跨运行时不能沿用旧缓存。 */
    public static final class PositionRiskScratch {
        private CoreInstrument instrument;
        private MarkPrice mark;
        private int symbolId = -1;
        private long marketRevision = Long.MIN_VALUE;
        private long scanMarketRevision = Long.MIN_VALUE;
        private AccountBook accountBook;
        private long priceSequence;
        private long unrealized;
        private long maintenance;
        private long equityDelta;
    }

    private static Page finishPage(
            RiskLaneProgress progress,
            int workUnits,
            boolean complete,
            RiskScanner.LiquidationBatch creations) {
        if (progress.complete() == complete) return new Page(progress, workUnits, creations);
        var result =
                new RiskLaneProgress(
                        progress.lastUserId(),
                        complete,
                        progress.userId(),
                        progress.phase(),
                        progress.positionCursor(),
                        progress.reservationCursor(),
                        progress.unrealizedPnlUnits(),
                        progress.maintenanceMarginUnits(),
                        progress.isolatedMarginUnits(),
                        progress.isolatedReservationUnits(),
                        progress.userRevision(),
                        progress.marketRevision());
        return new Page(result, workUnits, creations);
    }

    /** 一个账户 Lane 本批扫描的回执，Owner 收集后提交各 Lane 游标，并按固定顺序给新增强平需求分配编号。 */
    record Page(RiskLaneProgress progress, int workUnits, RiskScanner.LiquidationBatch creations) {}

    /** 单个用户在本批内的估值进度及工作量，用来区分用户已经算完与预算耗尽后还要继续两种情况。 */
    private record UserPage(RiskLaneProgress progress, int workUnits) {}

    public record State(
            int symbolId,
            int accountLaneId,
            long priceSequence,
            long scanStartPriceSequence,
            boolean riskComplete,
            boolean triggerComplete,
            int triggerPhase,
            long triggerPriceCursor,
            long triggerOrderCursor,
            long triggerUpperId,
            long triggerMarkPriceTicks,
            long triggerGeneratedAtEpochMillis,
            long triggerOcoOrderId,
            long triggerOcoCursor,
            long lastScheduledRevision,
            List<RiskLaneProgress> laneProgress) {
        public State {
            laneProgress = List.copyOf(laneProgress);
            if (laneProgress.size() > Long.SIZE
                    || symbolId < 0
                    || accountLaneId < 0
                    || accountLaneId >= Long.SIZE
                    || !laneProgress.isEmpty() && accountLaneId >= laneProgress.size()
                    || priceSequence < 0
                    || scanStartPriceSequence < 0
                    || scanStartPriceSequence > priceSequence
                    || triggerPhase < 0
                    || triggerPriceCursor < 0
                    || triggerOrderCursor < 0
                    || triggerUpperId < 0
                    || triggerMarkPriceTicks < 0
                    || triggerGeneratedAtEpochMillis < 0
                    || triggerOcoOrderId < 0
                    || triggerOcoCursor < 0
                    || lastScheduledRevision < 0) {
                throw new IllegalArgumentException("invalid runtime risk scan");
            }
        }

        public long lastUserId() {
            return laneProgress.isEmpty() ? 0 : laneProgress.get(accountLaneId).lastUserId();
        }

        public boolean complete() {
            return riskComplete && triggerComplete;
        }

        public State withTriggerProgress(
                boolean complete,
                int phase,
                long priceCursor,
                long orderCursor,
                long upperId,
                long markPriceTicks,
                long generatedAtEpochMillis) {
            return new State(
                    symbolId,
                    accountLaneId,
                    priceSequence,
                    scanStartPriceSequence,
                    riskComplete,
                    complete,
                    phase,
                    priceCursor,
                    orderCursor,
                    upperId,
                    markPriceTicks,
                    generatedAtEpochMillis,
                    triggerOcoOrderId,
                    triggerOcoCursor,
                    lastScheduledRevision,
                    laneProgress);
        }

        public State withTriggerOcoProgress(long orderId, long cursor) {
            return new State(
                    symbolId,
                    accountLaneId,
                    priceSequence,
                    scanStartPriceSequence,
                    riskComplete,
                    triggerComplete,
                    triggerPhase,
                    triggerPriceCursor,
                    triggerOrderCursor,
                    triggerUpperId,
                    triggerMarkPriceTicks,
                    triggerGeneratedAtEpochMillis,
                    orderId,
                    cursor,
                    lastScheduledRevision,
                    laneProgress);
        }
    }

    public record LiquidationOrder(
            long liquidationId,
            long userId,
            int symbolId,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            CoreInstrument instrument,
            long triggerPriceSequence,
            long signedQuantitySteps,
            long closeQuantitySteps,
            long deficitUnits,
            long executionPriceTicks,
            long liquidationFeeRatePpm,
            long liquidationFeeUnits,
            CoreLiquidationState.Status status,
            long nextCancelOrderId) {
        public LiquidationOrder {
            if (liquidationId <= 0
                    || userId <= 0
                    || symbolId < 0
                    || marginMode == null
                    || positionSide == null
                    || instrument == null
                    || triggerPriceSequence <= 0
                    || signedQuantitySteps == 0
                    || closeQuantitySteps <= 0
                    || closeQuantitySteps > Math.absExact(signedQuantitySteps)
                    || deficitUnits < 0
                    || executionPriceTicks < 0
                    || liquidationFeeRatePpm < 0
                    || liquidationFeeRatePpm > 1_000_000
                    || liquidationFeeUnits < 0
                    || status == null
                    || nextCancelOrderId < 0) {
                throw new IllegalArgumentException("invalid runtime liquidation");
            }
        }
    }

    @RequiredArgsConstructor
    public static final class LiquidationBatch {
        @Accessors(fluent = true, chain = false)
        @Getter
        private final int capacity;

        private Position[] positions;
        private long[] priceSequences;
        private int count;
        private long firstId;

        int size() {
            return count;
        }

        public void reset() {
            count = 0;
            firstId = 0;
        }

        void add(Position position, long priceSequence) {
            if (positions == null) {
                positions = new Position[capacity];
                priceSequences = new long[capacity];
            }
            CoreGuards.rejectStateIf(count == capacity, "risk creation budget exceeded");
            positions[count] = position;
            priceSequences[count++] = priceSequence;
        }

        long assign(long nextId) {
            long end = Math.addExact(nextId, count);
            firstId = nextId;
            return end;
        }

        void apply(AccountBook accountBook) {
            CoreGuards.rejectStateIf(firstId <= 0, "risk liquidation IDs not assigned");
            for (int i = 0; i < count; i++) {
                Position p = positions[i];
                accountBook.putLiquidation(
                        new RiskScanner.LiquidationOrder(
                                firstId + i,
                                p.userId(),
                                p.symbolId(),
                                p.marginMode(),
                                p.positionSide(),
                                p.instrument(),
                                priceSequences[i],
                                p.signedQuantitySteps(),
                                Math.absExact(p.signedQuantitySteps()),
                                0,
                                0,
                                0,
                                0,
                                CoreLiquidationState.Status.PLANNED,
                                0));
            }
        }
    }
}
