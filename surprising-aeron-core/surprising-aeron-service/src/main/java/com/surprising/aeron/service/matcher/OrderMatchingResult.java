package com.surprising.aeron.service.matcher;

import com.surprising.aeron.protocol.CoreGuards;
import exchange.core2.core.common.MatcherResult;
import exchange.core2.core.common.cmd.CommandResultCode;
import java.util.*;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 订单撮合事实的读取契约与控制撤单/合成回执实现，供账户结算和 Owner 完成处理使用。 */
public interface OrderMatchingResult {
    /** 决定如何处理撮合回执的业务分类，区分完全未改状态、已知前缀已执行、接受和无法安全继续的分歧。 */
    enum Outcome {
        REJECTED_UNCHANGED,
        KNOWN_PREFIX_APPLIED,
        APPLIED,
        FATAL_DIVERGENCE
    }

    boolean accepted();

    String resultCode();

    List<OrderCancelResult> cancellations();

    Outcome outcome();

    long nativeCoreSequence();

    long nativeMatcherSequence();

    int nativeMatcherShardId();

    boolean nativeMatches(long most, long least);

    List<MatcherResult.MatcherEvent> matcherEvents();

    /** 一条控制撤单或合成回执，保留接受状态、撤单前缀、事件和命令证据。Matcher 在发布前可原位补齐身份，避免仅为绑定再分配结果。 */
    final class Control implements OrderMatchingResult {
        @Accessors(fluent = true, chain = false)
        @Getter
        private final boolean accepted;

        @Accessors(fluent = true, chain = false)
        @Getter
        private final String resultCode;

        @Accessors(fluent = true, chain = false)
        @Getter
        private final List<OrderCancelResult> cancellations;

        @Accessors(fluent = true, chain = false)
        @Getter
        private final Outcome outcome;

        @Accessors(fluent = true, chain = false)
        @Getter
        private long nativeCoreSequence;

        private long nativeCommandIdMostSignificantBits;
        private long nativeCommandIdLeastSignificantBits;

        @Accessors(fluent = true, chain = false)
        @Getter
        private long nativeMatcherSequence;

        @Accessors(fluent = true, chain = false)
        @Getter
        private final List<MatcherResult.MatcherEvent> matcherEvents;

        public Control(boolean accepted, String resultCode) {
            this(accepted, resultCode, List.of(), false, List.of());
        }

        public Control(
                boolean accepted,
                String resultCode,
                List<OrderCancelResult> cancellations,
                boolean matcherStateChanged,
                List<MatcherResult.MatcherEvent> matcherEvents) {
            CoreGuards.rejectIf(
                    CoreGuards.isBlank(resultCode)
                            || cancellations == null
                            || matcherEvents == null,
                    "invalid matching result");
            this.accepted = accepted;
            this.resultCode = resultCode;
            this.cancellations = immutable(cancellations);
            this.outcome = classify(accepted, resultCode, matcherStateChanged);
            this.matcherEvents = matcherEvents;
        }

        public static Control fromNative(MatcherResult result) {
            Objects.requireNonNull(result, "matcher result");
            boolean accepted =
                    result.resultCode() == CommandResultCode.SUCCESS
                            || result.resultCode() == CommandResultCode.ACCEPTED;
            return new Control(
                    accepted,
                    result.resultCode().name(),
                    List.of(),
                    false,
                    Objects.requireNonNull(result.events(), "matcher events"));
        }

        @Override
        public int nativeMatcherShardId() {
            return -1;
        }

        public Control bindEvidenceInPlace(
                long coreSequence,
                long commandIdMostSignificantBits,
                long commandIdLeastSignificantBits,
                long matcherSequence) {
            nativeCoreSequence = coreSequence;
            nativeCommandIdMostSignificantBits = commandIdMostSignificantBits;
            nativeCommandIdLeastSignificantBits = commandIdLeastSignificantBits;
            nativeMatcherSequence = matcherSequence;
            return this;
        }

        public Control withCoreSequenceInPlace(long coreSequence) {
            CoreGuards.rejectIf(coreSequence <= 0, "coreSequence must be positive");
            if (nativeCoreSequence == coreSequence) return this;
            CoreGuards.rejectStateIf(nativeCoreSequence != 0, "matching result sequence mismatch");
            nativeCoreSequence = coreSequence;
            return this;
        }

        public void clearCoreSequence() {
            nativeCoreSequence = 0;
        }

        public static List<MatcherResult.MatcherEvent> concatenateEvents(
                Iterable<Control> results) {
            ArrayList<MatcherResult.MatcherEvent> events = new ArrayList<>();
            for (Control result : results) appendEvents(events, result.matcherEvents());
            return java.util.Collections.unmodifiableList(events);
        }

        public static void appendEvents(
                List<MatcherResult.MatcherEvent> destination,
                List<MatcherResult.MatcherEvent> source) {
            for (int index = 0; index < source.size(); index++) destination.add(source.get(index));
        }

        @Override
        public boolean nativeMatches(long most, long least) {
            return nativeCommandIdMostSignificantBits == most
                    && nativeCommandIdLeastSignificantBits == least;
        }

        private static Outcome classify(
                boolean accepted, String resultCode, boolean matcherStateChanged) {
            if ("EXCHANGE_CORE_FAILURE".equals(resultCode)
                    || "MATCHING_TIMEOUT".equals(resultCode)) {
                return Outcome.FATAL_DIVERGENCE;
            }
            if (accepted) return Outcome.APPLIED;
            return matcherStateChanged ? Outcome.KNOWN_PREFIX_APPLIED : Outcome.REJECTED_UNCHANGED;
        }

        private static <T> List<T> immutable(List<T> values) {
            if (values.isEmpty()
                    || values.getClass().getName().startsWith("java.util.ImmutableCollections$")) {
                return values;
            }
            return List.copyOf(values);
        }
    }
}
