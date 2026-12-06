package com.surprising.aeron.service.core.change;

import static org.assertj.core.api.Assertions.*;

import com.surprising.aeron.service.core.CoreStateTestFixtures;
import org.junit.jupiter.api.Test;

/** 检验业务值和预计算列对齐、已准备删除与未准备的区别、专用订单值冻结和回收；未使用第二列的测试只核对数组为空，不替代分配采样。 */
class RuntimeIndexedChangeBufferTest {
    @Test
    void freezesLiveAndAlreadyFrozenOrdersWithoutLosingDeletesOrReusingLiveValues() {
        var orders = new StateChangeBuffer.Orders();
        var live = CoreStateTestFixtures.order(11, 7, 0, 10).laneValue();
        live.applyCommitMetadataInPlace(10, 20);
        orders.putLive(11, live);
        orders.putPrepared(11, null);
        for (int id = 12; id < 50; id++) orders.putLive(id, null);
        orders.freezeValues();
        var frozen = orders.get(11);
        assertThat(frozen).isNotSameAs(live);
        assertThat(orders.hasPreparedAt(0)).isFalse();
        live.applyCommitMetadataInPlace(30, 40);
        orders.freezeValues();
        assertThat(orders.get(11)).isSameAs(frozen);
        assertThat(frozen.clusterPosition()).isEqualTo(20);
        assertThat(orders.containsKey(49)).isTrue();
        assertThat(orders.get(49)).isNull();
        orders.put(11, live);
        assertThat(orders.get(11)).isSameAs(frozen);
        assertThat(frozen.clusterPosition()).isEqualTo(40);
        orders.clear();
        for (int id = 0; id < 100; id++) orders.putLive(id, null);
        orders.clear(); // 未冻结的增长也允许释放
        assertThat(orders.isEmpty()).isTrue();
    }

    /** 多轮以 Void 预计算类型写入并接管，反射核对未使用 prepared 列始终为空、源已交空，Owner 仍可读取全部值。 */
    @Test
    void orderHandoffsDoNotAllocateUnusedPreparedColumns() throws Exception {
        // 模拟 Lane 输出的普通索引变化缓冲，未使用预计算列。
        var lane = new StateChangeBuffer.Indexed<String, Void>();
        // 接管模拟 Lane 输出的 Owner 变化视图。
        var owner =
                new StateChangeBuffer.OwnerIndexed<String, Void>(new StateChangeBuffer.Indexed<>());
        // 读取第二列数组的反射字段，用于检查未使用预计算列时长度仍为零。
        var prepared = StateChangeBuffer.Indexed.class.getDeclaredField("prepared");
        prepared.setAccessible(true);
        for (/* 当前源缓冲交接和 Owner 清理的轮次。 */ int round = 0; round < 3; round++) {
            for (/* 本次填充或核对的连续业务键下标。 */ int i = 0; i < 100; i++) lane.put(i, "value");
            owner.adopt(0, lane);
            assertThat(lane.isEmpty()).isTrue();
            assertThat((Object[]) prepared.get(lane)).isEmpty();
            for (/* 本次填充或核对的连续业务键下标。 */ int i = 0; i < 100; i++)
                assertThat(owner.get(i)).isEqualTo("value");
            owner.clear();
        }
    }

    /** 合并有预计算值、明确删除及未准备三种情况，再覆盖一个键，核对标记与 null 的区别没有丢失。 */
    @Test
    void coalescesStateAndPreparedIndexWithoutLosingDeletionOrFallback() {
        // 准备交给另一缓冲的业务变化源。
        var source = new StateChangeBuffer.Indexed<String, String>();
        // 接收业务变化和预计算事实的独立目标缓冲。
        var target = new StateChangeBuffer.Indexed<String, String>();
        source.put(1, "open");
        source.putPrepared(1, "active");
        source.put(2, "closed");
        source.putPrepared(2, null);
        source.put(3, "control");
        source.drainIndexedTo(target);
        assertThat(source.isEmpty()).isTrue();
        target.putIndexed(1, "filled", true, null);
        // 记录各键值、准备标记及索引结果的断言用 Map。
        var result = new java.util.HashMap<Long, String>();
        for (int slot = 0; slot < target.size(); slot++) {
            result.put(
                    target.keyAt(slot),
                    target.valueAt(slot)
                            + ":"
                            + target.hasPreparedAt(slot)
                            + ":"
                            + target.preparedAt(slot));
        }
        assertThat(result)
                .containsEntry(1L, "filled:true:null")
                .containsEntry(2L, "closed:true:null")
                .containsEntry(3L, "control:false:null");
        assertThat(target.size()).isEqualTo(3);
    }

    /** 拒绝源目标相同的排出，并让两个订单专用缓冲逐项交接；源命令槽清空后，目标应持有自己的独立订单值。 */
    @Test
    void directDrainKeepsFrozenOrderValuesAfterReleasingTheirSourceCells() {
        // 准备交给另一缓冲的业务变化源。
        var source = new StateChangeBuffer.Orders();
        // 接收业务变化和预计算事实的独立目标缓冲。
        var target = new StateChangeBuffer.Orders();
        source.put(11, CoreStateTestFixtures.order(11, 7, 0, 10));
        // 源订单缓冲命令槽的借用引用，源清理后其业务引用应被清空。
        var borrowed = source.get(11);
        assertThatThrownBy(() -> source.drainIndexedTo(source))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(source.get(11)).isSameAs(borrowed);
        source.drainIndexedTo(target);
        assertThat(source.isEmpty()).isTrue();
        assertThat(borrowed.instrument()).isNull();
        assertThat(target.get(11).orderId()).isEqualTo(11);
        assertThat(target.get(11).instrument()).isNotNull();
        assertThat(target.get(11)).isNotSameAs(borrowed);
    }

    /** 先扩容并保存多种预计算值，清空后检查引用释放，再填新键确认旧标记不泄漏。 */
    @Test
    void reuseAndGrowthDoNotRetainPreparedValues() throws Exception {
        // 检验扩容及跨轮次清理的索引变化缓冲。
        var buffer = new StateChangeBuffer.Indexed<String, String>();
        for (/* 本次填充或核对的连续业务键下标。 */ int i = 0; i < 100; i++) {
            buffer.put(i, "value");
            buffer.putPrepared(i, i % 3 == 0 ? null : "index");
        }
        buffer.clear();
        // 反射读取预计算列，以断言清空后无保留引用。
        var field = StateChangeBuffer.Indexed.class.getDeclaredField("prepared");
        field.setAccessible(true);
        assertThat((Object[]) field.get(buffer)).containsOnlyNulls();
        for (/* 本次填充或核对的连续业务键下标。 */ int i = 0; i < 100; i++) buffer.put(1000 + i, "next");
        for (int slot = 0; slot < buffer.size(); slot++) {
            assertThat(buffer.hasPreparedAt(slot)).isFalse();
            assertThat(buffer.preparedAt(slot)).isNull();
        }
        buffer.clear();
        assertThat(buffer.isEmpty()).isTrue();
        assertThat((Object[]) field.get(buffer)).containsOnlyNulls();
    }
}
