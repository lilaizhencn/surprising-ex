package com.surprising.aeron.service.account;

import static org.assertj.core.api.Assertions.*;

import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.CoreStateTestFixtures;
import com.surprising.aeron.service.core.identity.IdIndex;
import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;

/** 验证 Lane 客户身份的引用计数、空行复用、一次绑定和线程所有权；同数值键隔离通过直接导入模拟，不测量生产哈希碰撞概率。 */
class LaneClientIdentitiesTest {
    /** 同一身份持有两次后分别回滚及释放，检查错用户释放无效、文本清除，并让后续身份持续复用同一行及数组。 */
    @Test
    void referencesProtectAnAliasUntilBothOrdersReleaseItAndRowsRecycle() throws Exception {
        // 真实 Lane 的身份行表，当前测试线程串行访问。
        var table = new AccountPartition(0, 16).clientIdentities();
        assertThat(table.prepare(11, 7, "客户😀", true)).isEqualTo(-11);
        assertThat(table.prepare(11, 7, "客户😀", true)).isEqualTo(11);
        table.rollback(11, 7, "客户😀");
        assertThat(table.name(11, 7)).isEqualTo("客户😀");
        assertThat(table.publishedCount()).isOne();
        table.release(11, 8);
        assertThat(table.publishedCount()).isOne();
        table.release(11, 7);
        assertThat(table.publishedCount()).isZero();
        assertThat((String[]) field(table, "names"))
                .allMatch(/* 名字数组中的一个槽位，最后释放后应为 null。 */ v -> v == null);
        // 首次回收身份后的用户数组对象，后续单行周转应复用它。
        var rows = field(table, "users");
        for (/* 本轮需要准备、读取或释放的客户身份整数键。 */ long key = 12; key < 10_000; key++) {
            assertThat(table.prepare(key, 8, "other-" + key, true)).isEqualTo(-key);
            assertThat(table.find(11, 7, "客户😀")).isZero();
            table.release(key, 8);
        }
        assertThat(field(table, "users")).isSameAs(rows);
        assertThat(field(table, "nextRow")).isEqualTo(1);
        assertThat(table.publishedCount()).isZero();
    }

    /** 尝试同键不同用户或文本、错误回滚以及引用数溢出，要求原身份、数量及文本保持不变。 */
    @Test
    void collisionOverflowAndWrongRollbackDoNotChangeTheExistingIdentity() throws Exception {
        // 真实 Lane 的身份行表，当前测试线程串行访问。
        var table = new AccountPartition(0, 16).clientIdentities();
        table.prepare(17, 7, "original", true);
        assertThatThrownBy(() -> table.prepare(17, 8, "original", true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> table.prepare(17, 7, "different", true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> table.rollback(17, 7, "different"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(table.name(17, 7)).isEqualTo("original");
        assertThat(table.find(17, 8, "original")).isZero();
        ((long[]) field(table, "references"))[0] = Long.MAX_VALUE;
        assertThatThrownBy(() -> table.prepare(17, 7, "original", true))
                .isInstanceOf(ArithmeticException.class);
        assertThat(((long[]) field(table, "references"))[0]).isEqualTo(Long.MAX_VALUE);
        assertThat(table.publishedCount()).isOne();
    }

    /** 先容纳一千零二十四个身份，再滑动删除最旧并加入新键，要求全部存活文本正确且完成初始扩容后复用名字数组。 */
    @Test
    void growthAndBackShiftDeletionKeepEveryLiveIdentityAcrossWraps() throws Exception {
        // 真实 Lane 的身份行表，当前测试线程串行访问。
        var table = new AccountPartition(0, 16).clientIdentities();
        // 滑动窗口始终保持的存活身份数量，一千零二十四。
        int live = 1024;
        for (/* 本轮需要准备、读取或释放的客户身份整数键。 */ long key = 1; key <= live; key++)
            table.prepare(key, 7, "id-" + key, true);
        // 完成初始增长后的名字数组对象，后续滑动窗口不应替换它。
        var names = field(table, "names");
        for (/* 本轮需要准备、读取或释放的客户身份整数键。 */ long key = 1; key <= 10_000; key++) {
            assertThat(table.name(key, 7)).isEqualTo("id-" + key);
            table.release(key, 7);
            // 本轮补入滑动窗口末端的新身份键。
            long next = key + live;
            table.prepare(next, 7, "id-" + next, true);
        }
        assertThat(field(table, "names")).isSameAs(names);
        assertThat(table.publishedCount()).isEqualTo(live);
        for (/* 本轮需要准备、读取或释放的客户身份整数键。 */ long key = 10_001; key <= 10_000 + live; key++)
            assertThat(table.name(key, 7)).isEqualTo("id-" + key);
    }

    /** 首次装载前绑定一次；重复绑定被拒绝，原身份及引用次数保持。 */
    @Test
    void oneBindingKeepsLaneAuthorityAndRejectsRebindingWithoutChangingReferences() {
        var identities = new IdIndex();
        assertThatThrownBy(() -> identities.clientKey(7, "unbound"))
                .isInstanceOf(IllegalStateException.class);
        try (var accountBook = new AccountBook();
                var other = new AccountBook()) {
            identities.bindClientLanes(accountBook);
            long first =
                    IdIndex.clientKeyValue(
                            identities.prepareClientKeyInLane(
                                    accountBook.accountLane(accountBook.accountLaneId(7)),
                                    7,
                                    "first"));
            IdIndex.clientKeyValue(
                    identities.prepareClientKeyInLane(
                            accountBook.accountLane(accountBook.accountLaneId(7)), 7, "first"));
            long second = identities.clientKey(8, "second");
            assertThatThrownBy(() -> identities.bindClientLanes(other))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> identities.bindClientLanes(accountBook))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(identities.clientIdentityCount()).isEqualTo(2);
            assertThat(identities.findClientKeyValue(7, "first")).isEqualTo(first);
            assertThat(identities.findClientKeyValue(8, "second")).isEqualTo(second);
            identities.releaseClientKeyInLane(
                    accountBook.accountLane(accountBook.accountLaneId(7)), 7, first);
            assertThat(identities.clientOrderId(7, first)).isEqualTo("first");
            identities.releaseClientKeyInLane(
                    accountBook.accountLane(accountBook.accountLaneId(7)), 7, first);
            assertThat(identities.findClientKeyValue(7, "first")).isZero();
            assertThat(identities.clientOrderId(8, second)).isEqualTo("second");
            assertThat(identities.clientIdentityCount()).isOne();
        }
    }

    /** 外部线程不能读写身份，Owner 回收复用身份行后旧文本保持不变。 */
    @Test
    void foreignThreadCannotAccessIdentityRowsAndDelayedReadersKeepOwnedNames() throws Exception {
        // 被验证冷绑定与 Lane 路由规则的运行时身份字典。
        var identities = new IdIndex();
        try (/* 当前测试使用的目标运行时，作用域结束关闭账户工作资源。 */ var accountBook = new AccountBook()) {
            identities.bindClientLanes(accountBook);
            // 本轮需要准备、读取或释放的客户身份整数键。
            long key =
                    IdIndex.clientKeyValue(
                            identities.prepareClientKeyInLane(
                                    accountBook.accountLane(accountBook.accountLaneId(7)),
                                    7,
                                    "retained-name"));

            CoreStateTestFixtures.assertForeignThreadRejected(
                    () -> identities.findClientKeyValue(7, "retained-name"));
            CoreStateTestFixtures.assertForeignThreadRejected(
                    () -> identities.clientOrderId(7, key));
            var partition = accountBook.accountLane(accountBook.accountLaneId(7));
            CoreStateTestFixtures.assertForeignThreadRejected(
                    () -> identities.prepareClientKeyInLane(partition, 7, "foreign-write"));
            String name = identities.clientOrderId(7, key);
            assertThat(name).isEqualTo("retained-name");
            accountBook.dispatchControlLanes(
                    accountBook
                            .topology()
                            .accountLaneMask(
                                    7), /* 控制回调提供的 Lane 编号，本用例通过 currentLaneCommandScope 取得实际 Lane，不读取此参数。 */
                    ignored -> {
                        // 当前控制回调实际拥有的账户 Lane。
                        var lane = accountBook.currentLaneCommandScope();
                        identities.releaseClientKeyInLane(lane, 7, key);
                        identities.prepareClientKeyInLane(lane, 7, "next-name");
                        return null;
                    });
            assertThat(accountBook.pollControlLanes()).isTrue();
            assertThat(name).isEqualTo("retained-name");
            assertThat(identities.clientIdentityCount()).isOne();
            assertThat(identities.findClientKeyValue(7, "retained-name")).isZero();
            try (/* 用来检查活跃状态下不允许冷重绑定的另一个独立运行时。 */ var otherRuntime = new AccountBook()) {
                assertThatThrownBy(() -> identities.bindClientLanes(otherRuntime))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
    }

    /** 同键冲突不能覆盖其他用户的身份，也不能使用外来账户表。 */
    @Test
    void sharedPartitionRejectsConflictingKeysAndForeignTables() {
        var identities = new IdIndex();
        try (var book = new AccountBook()) {
            identities.bindClientLanes(book);
            var lane = book.accountLane(0);
            lane.clientIdentities.prepare(19, 7, "first-name", false);
            assertThatThrownBy(() -> lane.clientIdentities.prepare(19, 9, "second-name", false))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() ->
                            identities.prepareClientKeyInLane(
                                    new AccountPartition(0, 16), 9, "foreign"))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(identities.clientOrderId(7, 19)).isEqualTo("first-name");
            identities.releaseClientKeyInLane(lane, 7, 19);
            lane.clientIdentities.prepare(19, 9, "second-name", false);
            assertThat(identities.clientOrderId(9, 19)).isEqualTo("second-name");
            assertThat(identities.clientIdentityCount()).isOne();
        }
    }

    /**
     * 反射读取行表内部数组或计数，用于断言复用和溢出前后状态。
     *
     * @param value 要反射读取内部字段的实例
     * @param name 需要读取的字段名称
     */
    private static Object field(Object value, String name) throws Exception {
        // 按名字定位并开放访问的反射 Field。
        Field field = value.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(value);
    }
}
