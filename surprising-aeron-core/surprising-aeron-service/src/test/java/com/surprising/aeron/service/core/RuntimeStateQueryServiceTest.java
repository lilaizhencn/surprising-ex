package com.surprising.aeron.service.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.AccountBalance;
import com.surprising.aeron.service.account.UserAccount;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.order.Order;
import com.surprising.aeron.service.order.OrderFundsReservation;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.query.StateQueries;
import com.surprising.product.api.ProductLine;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 验证账户运行时索引能生成与业务快照一致的用户、普通订单和客户端订单视图及哈希，同时检查缺失查询不扩展身份表，完整用户查询不能无限物化实体。 */
class RuntimeStateQueryServiceTest {

    /** 直接准备用户余额、冻结、持仓、杠杆和订单索引，查询后核对实体条数，并用清理前固定夹具的哈希常量核对字段顺序，客户端标识查询也应命中同一订单。 */
    @Test
    void buildsUserOrderAndClientQueriesFromRuntimeIndexes() {
        // 本用例共用的运行时身份映射，客户端身份路由绑定到同一个运行时。
        IdIndex identities = new IdIndex();
        // 本测试直接写入账户及订单索引的运行时，查询与物化参照都从它读取。
        AccountBook accountBook = new AccountBook();
        identities.bindClientLanes(accountBook);
        accountBook.setMetadata(ProductLine.LINEAR_PERPETUAL, 7);
        // 合约 1 的整数编号，冻结、持仓和订单都使用同一身份。
        int symbolId = identities.symbolId("1");
        // 当前测试资产的整数编号，基本用例为 USDT，超限用例每次创建不同资产。
        int assetId = identities.assetId("USDT");
        // 提供给当前持仓和订单的线性永续合约配置。
        var instrument = CoreStateTestFixtures.runtimeInstrument();
        accountBook.registerInstrument(instrument);
        // 用户 1001 的 client-71 客户端订单身份，映射到 Core 订单 71。
        long clientKey = identities.clientKey(1001, "client-71");
        // 用户 1001 在合约 1 的净持仓整数键。
        long positionKey = identities.positionKey(1001, "1");
        accountBook.putUser(
                new UserAccount(ProductLine.LINEAR_PERPETUAL, 1001, 3, CorePositionMode.ONE_WAY));
        accountBook.putBalance(new AccountBalance(1001, assetId, 1_000, 150));
        accountBook.putReservation(
                new OrderFundsReservation(
                        71,
                        1001,
                        symbolId,
                        ReservationKind.DERIVATIVE_MARGIN,
                        assetId,
                        100,
                        0,
                        0,
                        2));
        accountBook.putPosition(
                positionKey,
                new Position(
                        1001,
                        symbolId,
                        assetId,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        instrument,
                        2,
                        60_000,
                        120_000,
                        7,
                        50));
        accountBook.putLeverage(new CoreLeverageKey(1001, "1", CoreMarginMode.CROSS), 5_000_000);
        accountBook.putOrder(
                new Order(
                        71,
                        ProductLine.LINEAR_PERPETUAL,
                        1001,
                        symbolId,
                        instrument,
                        CoreOrderSide.BUY,
                        60_000,
                        2,
                        0,
                        2,
                        false,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        CoreOrderType.LIMIT,
                        CoreTimeInForce.GTC,
                        false,
                        "client-71",
                        UUID.fromString("10000000-0000-0000-0000-000000000071"),
                        -10,
                        25,
                        0,
                        1_000,
                        1_000,
                        9,
                        CoreOrderStatus.OPEN,
                        1));
        accountBook.putClientOrder(1001, clientKey, 71);

        // 在该用户所属 Lane 内组装的完整用户查询结果。
        var user =
                StateQueries.userState(
                        accountBook, accountBook.accountLaneForUser(1001), identities, 1001, false);
        // 按 Core 订单编号 71 直接查询的订单结果。
        var order =
                StateQueries.orderState(
                        accountBook, accountBook.accountLaneForUser(1001), identities, 71, false);
        // 按用户及客户端标识查询的结果，应与直接订单编号查询完全相同。
        var clientOrder =
                StateQueries.clientOrderState(
                        accountBook,
                        accountBook.accountLaneForUser(1001),
                        identities,
                        1001,
                        "client-71");

        assertThat(user.found()).isTrue();
        assertThat(
                        StateQueries.userState(
                                        accountBook,
                                        accountBook.accountLaneForUser(1001),
                                        identities,
                                        1001,
                                        true)
                                .stateHash())
                .isEqualTo(4_392_142_050_606_229_068L);
        assertThat(user.stateHash()).isZero();
        assertThat(user.view().balances()).hasSize(1);
        assertThat(user.view().reservations()).hasSize(1);
        assertThat(user.view().positions()).hasSize(1);
        assertThat(user.view().leverages()).hasSize(1);
        assertThat(order.found()).isTrue();
        var orderHash =
                StateQueries.orderState(
                        accountBook, accountBook.accountLaneForUser(1001), identities, 71, true);
        assertThat(orderHash.stateHash()).isEqualTo(2_473_578_025_272_220_416L);
        assertThat(orderHash.view()).isNull();
        assertThat(order.stateHash()).isZero();
        assertThat(clientOrder).isEqualTo(order);
    }

    /** 查询不存在的客户端订单标识应返回未找到，前后客户端身份数量保持不变，不能因只读查询分配新身份。 */
    @Test
    void missingClientLookupDoesNotAllocateAnIdentity() {
        // 本用例共用的运行时身份映射，客户端身份路由绑定到同一个运行时。
        IdIndex identities = new IdIndex();
        // 本测试直接写入账户及订单索引的运行时，查询与物化参照都从它读取。
        AccountBook accountBook = new AccountBook();
        identities.bindClientLanes(accountBook);
        // 缺失客户端查询之前的身份表数量，查询后不能增加。
        long before = identities.clientIdentityCount();

        // 不存在客户端标识的只读查询结果，found 应为 false。
        var result =
                StateQueries.clientOrderState(
                        accountBook,
                        accountBook.accountLaneForUser(1001),
                        identities,
                        1001,
                        "missing");

        assertThat(result.found()).isFalse();
        assertThat(identities.clientIdentityCount()).isEqualTo(before);
    }

    /** 为一个现货用户放入比完整查询上限多一条的资产余额，完整用户查询应给出 tooLarge 标记，不返回无界投影。 */
    @Test
    void rejectsAnUnboundedUserProjection() {
        // 本用例共用的运行时身份映射，客户端身份路由绑定到同一个运行时。
        IdIndex identities = new IdIndex();
        // 本测试直接写入账户及订单索引的运行时，查询与物化参照都从它读取。
        AccountBook accountBook = new AccountBook();
        identities.bindClientLanes(accountBook);
        accountBook.setMetadata(ProductLine.SPOT, 1);
        accountBook.putUser(new UserAccount(ProductLine.SPOT, 1001, 1, CorePositionMode.ONE_WAY));
        for (
                /* 给同一用户构造不同资产余额的循环下标，遍历到上限加一条。 */ int index = 0;
                index <= StateQueries.MAX_USER_QUERY_ENTITIES;
                index++) {
            // 当前测试资产的整数编号，基本用例为 USDT，超限用例每次创建不同资产。
            int assetId = identities.assetId("ASSET" + index);
            accountBook.putBalance(new AccountBalance(1001, assetId, 1, 0));
        }

        assertThat(
                        StateQueries.userState(
                                        accountBook,
                                        accountBook.accountLaneForUser(1001),
                                        identities,
                                        1001,
                                        false)
                                .tooLarge())
                .isTrue();
    }
}
