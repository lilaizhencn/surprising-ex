package com.surprising.aeron.service.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.protocol.CoreResultCode;
import com.surprising.aeron.service.matcher.OrderMatchingResult;
import com.surprising.aeron.service.result.CommandResultBuilder;
import com.surprising.aeron.support.collection.PrimitiveLongChangeSet;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** 验证固定命令槽池的 Matcher 路由、账户确认、普通结果首项保留、拒绝原因及挂起提交缓冲所有权。资金数据是用于容器转交的人工 posting，不执行真实账户扣减或财库守恒校验。 */
class CommandSlotRingTest {

    /** 即使 账户已收齐，Matcher 路由未释放仍不能回收；错误分片释放拒绝，正确释放后相同低位新序号的路由必须为负一。 */
    @Test
    void matcherRouteMustBeConsumedBeforeTheSequenceSlotCanBeReused() {
        // 当前固定容量命令槽池。
        var ring = new OrderCommandQueue.Pool(2);
        // 当前已占用的命令槽。
        var context = ring.claim(1);
        context.claimMatcherSubmission(0);
        context.result(
                new OrderMatchingResult.Control(true, "ACCEPTED").withCoreSequenceInPlace(1), true);
        context.completeAccountCommit();
        assertThatThrownBy(() -> ring.release(1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> context.releaseMatcherSubmission(1))
                .isInstanceOf(IllegalStateException.class);
        context.releaseMatcherSubmission(0);
        ring.release(1);
        assertThat(ring.claim(3).submittedMatcherShard()).isEqualTo(-1);
    }

    /** 不同序号分别保存变化和发布标记，恢复一个槽不修改另一个槽。 */
    @Test
    void suspendedSequencesKeepTheirOwnChangesAndPublicationFlags() {
        var ring = new OrderCommandQueue.Pool(4);
        var first = ring.claim(1);
        var second = ring.claim(2);
        var builder = new CommandResultBuilder(null);
        builder.changedUserIds().add(11L);
        builder.changedOrderIds().add(101L);
        first.suspendCommitContext(builder, true);
        builder.changedUserIds().add(22L);
        builder.changedOrderIds().add(202L);
        second.suspendCommitContext(builder, false);
        first.restoreCommitContext(builder);
        assertThat(builder.changedUserIds()).containsExactly(11L);
        assertThat(builder.changedOrderIds()).containsExactly(101L);
        assertThat(first.commitSnapshotDirty()).isTrue();
        first.clearCommitContext();
        ring.discard(1);
        second.restoreCommitContext(builder);
        assertThat(builder.changedUserIds()).containsExactly(22L);
        assertThat(builder.changedOrderIds()).containsExactly(202L);
        assertThat(second.commitSnapshotDirty()).isFalse();
        second.clearCommitContext();
        ring.discard(2);
        assertThat(builder.changedUserIds()).containsExactly(22L);
        assertThat(builder.changedOrderIds()).containsExactly(202L);
    }

    @Test
    void controlChangesRequireAResultAndCannotReopenACommittedAccount() {
        var context = new OrderCommandQueue.Pool(4).claim(1);
        assertThatThrownBy(context::requireAccountCommit).isInstanceOf(IllegalStateException.class);
        context.result(
                new OrderMatchingResult.Control(true, "ACCEPTED").withCoreSequenceInPlace(1),
                false);
        assertThat(context.complete()).isTrue();
        context.requireAccountCommit();
        assertThat(context.complete()).isFalse();
        assertThat(context.accountRequired()).isTrue();
        context.completeAccountCommit();
        assertThat(context.complete()).isTrue();
        assertThatThrownBy(context::completeAccountCommit)
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(context::requireAccountCommit).isInstanceOf(IllegalStateException.class);
    }

    /** 反射检查 OrderCommand 的直接声明字段里没有类型恰好为 CompletableFuture 的字段；不递归检查子对象或所有分配行为。 */
    @Test
    void commandContextDoesNotRetainAPerCommandMatchingFuture() {
        assertThat(
                        Arrays.stream(OrderCommand.class.getDeclaredFields())
                                .anyMatch(/* 反射枚举到的 OrderCommand 直接声明字段。 */ field ->
                                        field.getType()
                                                == java.util.concurrent.CompletableFuture.class))
                .isFalse();
    }

    @Test
    void acceptsOneAccountCommitAndReleasesTheResultReference() {
        // 当前固定容量命令槽池。
        OrderCommandQueue.Pool ring = new OrderCommandQueue.Pool(4);
        // 当前已占用的命令槽。
        OrderCommand context = ring.claim(1);
        // 人工撮合事实，绑定同一 Core 序号后用于 账户确认。
        OrderMatchingResult.Control result =
                new OrderMatchingResult.Control(true, "ACCEPTED").withCoreSequenceInPlace(1);
        context.result(result, true);
        assertThat(context.complete()).isFalse();
        context.completeAccountCommit();
        assertThat(context.complete()).isTrue();
        assertThat(context.accountCommitted()).isTrue();
        assertThat(context.matchingResult()).isSameAs(result);
        ring.release(1);
        assertThat(ring.inFlight()).isZero();
        assertThat(ring.highWaterMark()).isEqualTo(1);
    }

    /** 同步辅助发布两次同 Core 序号结果，要求收集仍是第一项、第二次取空，随后丢弃预备槽；不同于 Matcher 路由的严格重复发布入口。 */
    @Test
    void storesSynchronousMatchingResultAndKeepsTheFirstCompletion() {
        // 当前固定容量命令槽池。
        OrderCommandQueue.Pool ring = new OrderCommandQueue.Pool(4);
        // 当前已占用的命令槽。
        OrderCommand context = ring.claim(3);
        // 首个槽或首个同步完成结果，具体见当前声明。
        OrderMatchingResult.Control first =
                new OrderMatchingResult.Control(true, "SUCCESS").withCoreSequenceInPlace(3);
        // 同 Core 序号的迟到普通辅助结果，不能覆盖已经保存的第一项。
        OrderMatchingResult.Control duplicate =
                new OrderMatchingResult.Control(false, "LATE").withCoreSequenceInPlace(3);

        context.publishMatchingCompletion(first);
        context.publishMatchingCompletion(duplicate);

        assertThat(context.takeMatchingCompletion()).isSameAs(first);
        assertThat(context.takeMatchingCompletion()).isNull();
        context.resetMatchingContinuation();
        ring.discard(3);
    }

    @Test
    void rejectsUnexpectedDuplicateAndOutOfSequenceCompletions() {
        var context = new OrderCommandQueue.Pool(4).claim(1);
        var result = new OrderMatchingResult.Control(true, "ACCEPTED").withCoreSequenceInPlace(2);
        assertThatThrownBy(context::completeAccountCommit)
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> context.result(result, true))
                .isInstanceOf(IllegalStateException.class);
        context.result(
                new OrderMatchingResult.Control(true, "ACCEPTED").withCoreSequenceInPlace(1),
                false);
        assertThatThrownBy(context::completeAccountCommit)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unexpected");
        context.requireAccountCommit();
        context.completeAccountCommit();
        assertThatThrownBy(context::completeAccountCommit)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("duplicate");
    }

    /** 在槽内首次保存撮合拒绝码并读取，第二个拒绝原因不能覆盖，最后丢弃槽。 */
    @Test
    void storesMatchingRejectionInTheSequenceSlot() {
        // 当前固定容量命令槽池。
        OrderCommandQueue.Pool ring = new OrderCommandQueue.Pool(4);
        // 当前已占用的命令槽。
        OrderCommand context = ring.claim(1);

        context.rejectMatching(CoreResultCode.MATCHING_REJECTED);

        assertThat(context.hasMatchingRejection()).isTrue();
        assertThat(context.matchingRejection()).isEqualTo(CoreResultCode.MATCHING_REJECTED);
        assertThatThrownBy(() -> context.rejectMatching(CoreResultCode.INVALID_COMMAND))
                .isInstanceOf(IllegalStateException.class);
        ring.discard(1);
    }

    /** 挂起用户、订单变更，检查发布标记及数据，清上下文后丢弃槽。 */
    @Test
    void ownsSuspendedCommitStateBySequence() {
        // 当前固定容量命令槽池。
        OrderCommandQueue.Pool ring = new OrderCommandQueue.Pool(4);
        // 当前已占用的命令槽。
        OrderCommand context = ring.claim(2);
        // 当前结果构建器。
        CommandResultBuilder builder = new CommandResultBuilder(null);
        builder.changedUserIds().add(7L);
        builder.changedOrderIds().add(11L);
        context.suspendCommitContext(builder, true);

        assertThat(context.hasCommitContext()).isTrue();
        assertThat(context.commitChangedUserIds()).containsExactly(7L);
        assertThat(context.commitChangedOrderIds()).containsExactly(11L);
        assertThat(context.commitSnapshotDirty()).isTrue();
        context.clearCommitContext();
        assertThat(context.hasCommitContext()).isFalse();

        ring.discard(2);
    }

    /** 记录挂起前及恢复构建器原有缓冲对象，恢复后要求原数据缓冲交回、备用缓冲进入槽，直接以对象身份验证交换。 */
    @Test
    void restoresSuspendedPrimitiveChangeBuffersByOwnershipTransfer() {
        // 当前固定容量命令槽池。
        OrderCommandQueue.Pool ring = new OrderCommandQueue.Pool(2);
        // 当前已占用的命令槽。
        OrderCommand context = ring.claim(1);
        // 提交输入被挂起的原构建器。
        CommandResultBuilder suspended = new CommandResultBuilder(null);
        suspended.changedUserIds().add(7L);
        suspended.changedOrderIds().add(11L);
        // 原用户变更缓冲的对象引用。
        PrimitiveLongChangeSet userBuffer = suspended.changedUserIds();
        // 原订单变更缓冲的对象引用。
        PrimitiveLongChangeSet orderBuffer = suspended.changedOrderIds();
        context.suspendCommitContext(suspended, false);
        // 挂起后交给原构建器的备用用户缓冲。
        PrimitiveLongChangeSet suspendedReusableUserIds = suspended.changedUserIds();
        // 挂起后交给原构建器的备用订单缓冲。
        PrimitiveLongChangeSet suspendedReusableOrderIds = suspended.changedOrderIds();

        // 准备接回挂起输入的构建器。
        CommandResultBuilder restored = new CommandResultBuilder(null);
        // 恢复构建器原有、交换后由槽持有的用户缓冲。
        PrimitiveLongChangeSet restoredReusableUserIds = restored.changedUserIds();
        // 恢复构建器原有、交换后由槽持有的订单缓冲。
        PrimitiveLongChangeSet restoredReusableOrderIds = restored.changedOrderIds();
        context.restoreCommitContext(restored);

        assertThat(restored.changedUserIds()).isSameAs(userBuffer);
        assertThat(restored.changedOrderIds()).isSameAs(orderBuffer);
        assertThat(suspendedReusableUserIds).isNotSameAs(userBuffer);
        assertThat(suspendedReusableOrderIds).isNotSameAs(orderBuffer);
        assertThat(context.commitChangedUserIds()).isSameAs(restoredReusableUserIds);
        assertThat(context.commitChangedOrderIds()).isSameAs(restoredReusableOrderIds);
        context.clearCommitContext();
        ring.discard(1);
    }
}
