package com.surprising.aeron.service.matcher;

import exchange.core2.core.common.MatcherEventType;
import exchange.core2.core.common.MatcherTradeEvent;
import exchange.core2.core.common.cmd.CommandResultCode;
import exchange.core2.core.common.cmd.OrderCommand;
import java.util.*;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 每个在途命令持有自己的结果槽。发布后直至结算与响应消费结束，事件值保持稳定。 */
@Getter
@Accessors(fluent = true)
public final class MatcherResult {
    private long sequence, orderId, uid, timestamp;
    private int symbol;
    private CommandResultCode resultCode;
    private boolean postOnlyRejected;
    private final EventList events = new EventList();

    private MatcherResult() {}

    public MatcherResult(
            long sequence,
            long orderId,
            int symbol,
            long uid,
            long timestamp,
            CommandResultCode code,
            List<MatcherEvent> events) {
        this.sequence = sequence;
        this.orderId = orderId;
        this.symbol = symbol;
        this.uid = uid;
        this.timestamp = timestamp;
        resultCode = Objects.requireNonNull(code);
        captureEvents(events);
    }

    public static MatcherResult commandSlot() {
        return new MatcherResult();
    }

    public List<MatcherEvent> events() {
        return events;
    }

    public boolean accepted() {
        return resultCode == CommandResultCode.SUCCESS || resultCode == CommandResultCode.ACCEPTED;
    }

    public String codeName() {
        return postOnlyRejected ? "MATCHING_POST_ONLY_FAILED" : resultCode.name();
    }

    MatcherResult capture(long sequence, OrderCommand cmd, CommandResultCode code) {
        this.sequence = sequence;
        orderId = cmd.orderIdLo;
        uid = cmd.uidLo;
        timestamp = cmd.timestamp;
        symbol = cmd.symbol;
        resultCode = code;
        postOnlyRejected = false;
        events.count = 0;
        for (MatcherTradeEvent e = cmd.matcherEvent; e != null; e = e.nextEvent) {
            if (e.matchedOrderIdHi != 0 || e.matchedOrderUidHi != 0)
                throw new IllegalStateException("unexpected UUID in matcher result");
            events.next()
                    .set(
                            e.eventType,
                            e.section,
                            e.activeOrderCompleted,
                            e.matchedOrderIdLo,
                            e.matchedOrderUidLo,
                            e.matchedOrderCompleted,
                            e.price,
                            e.size,
                            e.bidderHoldPrice);
        }
        return this;
    }

    MatcherResult rejectPostOnly(long sequence, OrderCommand cmd) {
        capture(sequence, cmd, null);
        postOnlyRejected = true;
        events.next()
                .set(
                        MatcherEventType.REJECT,
                        0,
                        true,
                        0,
                        0,
                        false,
                        cmd.price,
                        cmd.size,
                        cmd.reserveBidPrice);
        return this;
    }

    void capture(MatcherResult source) {
        sequence = source.sequence;
        orderId = source.orderId;
        uid = source.uid;
        timestamp = source.timestamp;
        symbol = source.symbol;
        resultCode = source.resultCode;
        postOnlyRejected = source.postOnlyRejected;
        captureEvents(source.events);
    }

    public void captureEvents(List<MatcherEvent> source) {
        if (source == events) return;
        events.count = 0;
        for (int i = 0; i < source.size(); i++) {
            var e = source.get(i);
            events.next()
                    .set(
                            e.eventType,
                            e.section,
                            e.activeOrderCompleted,
                            e.matchedOrderId,
                            e.matchedOrderUid,
                            e.matchedOrderCompleted,
                            e.price,
                            e.size,
                            e.bidderHoldPrice);
        }
    }

    public void clearCommandSlot() {
        sequence = orderId = uid = timestamp = 0;
        symbol = events.count = 0;
        resultCode = null;
        postOnlyRejected = false;
    }

    private static final class EventList extends AbstractList<MatcherEvent>
            implements RandomAccess {
        private MatcherEvent[] slots = new MatcherEvent[2];
        private int count;

        MatcherEvent next() {
            if (count == slots.length) slots = Arrays.copyOf(slots, count * 2);
            if (slots[count] == null) slots[count] = new MatcherEvent();
            return slots[count++];
        }

        @Override
        public int size() {
            return count;
        }

        @Override
        public MatcherEvent get(int index) {
            return slots[Objects.checkIndex(index, count)];
        }
    }

    @Getter
    @Accessors(fluent = true)
    @lombok.EqualsAndHashCode
    public static final class MatcherEvent {
        private MatcherEventType eventType;
        private int section;
        private boolean activeOrderCompleted, matchedOrderCompleted;
        private long matchedOrderId, matchedOrderUid, price, size, bidderHoldPrice;

        private MatcherEvent() {}

        public MatcherEvent(
                MatcherEventType type,
                int section,
                boolean activeDone,
                long id,
                long uid,
                boolean makerDone,
                long price,
                long size,
                long hold) {
            set(type, section, activeDone, id, uid, makerDone, price, size, hold);
        }

        private void set(
                MatcherEventType type,
                int section,
                boolean activeDone,
                long id,
                long uid,
                boolean makerDone,
                long price,
                long size,
                long hold) {
            eventType = type;
            this.section = section;
            activeOrderCompleted = activeDone;
            matchedOrderId = id;
            matchedOrderUid = uid;
            matchedOrderCompleted = makerDone;
            this.price = price;
            this.size = size;
            bidderHoldPrice = hold;
        }
    }
}
