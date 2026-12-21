package com.surprising.aeron.service.account;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.model.CoreStateModels.CoreLeverageKey;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreMarginMode;
import com.surprising.aeron.service.core.AccountBook;
import org.junit.jupiter.api.Test;

/** 同一查找对象在不同用户、合约和保证金模式间复用。 */
class RuntimeLeverageLookupTest {
    @Test
    void foreignThreadCannotReadLeverageOrMutateBalances() throws Exception {
        try (var book = new AccountBook()) {
            book.putUser(new UserAccount(7));
            book.putBalance(new AccountBalance(7, 3, 1000, 0));
            book.putLeverage(new CoreLeverageKey(7, "1", CoreMarginMode.CROSS), 2_000_000);
            var lane = book.accountLane(0);
            com.surprising.aeron.service.core.CoreStateTestFixtures.assertForeignThreadRejected(
                    () -> book.leverage(lane, 7, "1", CoreMarginMode.CROSS));
            com.surprising.aeron.service.core.CoreStateTestFixtures.assertForeignThreadRejected(
                    () -> book.replaceBalance(7, 3, 0, 0));
            assertThat(book.balance(7, 3).availableUnits()).isEqualTo(1000);
            assertThat(book.leverage(lane, 7, "1", CoreMarginMode.CROSS)).isEqualTo(2_000_000L);
        }
    }

    @Test
    void lookupAndBalanceUpdatesStayIsolatedByUser() {
        try (var book = new AccountBook()) {
            for (long user : new long[] {7, 8}) {
                book.putUser(new UserAccount(user));
                book.putBalance(new AccountBalance(user, 3, 1000, 0));
            }
            book.putLeverage(new CoreLeverageKey(7, "1", CoreMarginMode.CROSS), 2_000_000);
            book.putLeverage(new CoreLeverageKey(8, "2", CoreMarginMode.ISOLATED), 3_000_000);
            book.clearChangedKeys();
            book.dispatchControlLanes(
                    1,
                    id -> {
                        var lane = book.currentLaneCommandScope();
                        for (int i = 0; i < 256; i++) {
                            assertThat(book.leverage(lane, 7, "1", CoreMarginMode.CROSS))
                                    .isEqualTo(2_000_000L);
                            assertThat(book.leverage(lane, 8, "2", CoreMarginMode.ISOLATED))
                                    .isEqualTo(3_000_000L);
                            assertThat(book.leverage(lane, 8, "1", CoreMarginMode.CROSS)).isNull();
                            assertThat(book.leverage(lane, 7, "1", CoreMarginMode.ISOLATED))
                                    .isNull();
                            assertThat(book.leverage(lane, 8, "2", CoreMarginMode.CROSS)).isNull();
                            book.replaceBalance(7, 3, 900, 100);
                            book.replaceBalance(8, 3, 800, 200);
                        }
                        return true;
                    });
            assertThat(book.pollControlLanes()).isTrue();
            assertThat(book.controlLaneResult(0)).isEqualTo(true);
            assertThat(book.balance(7, 3).availableUnits()).isEqualTo(900);
            assertThat(book.balance(7, 3).lockedUnits()).isEqualTo(100);
            assertThat(book.balance(8, 3).availableUnits()).isEqualTo(800);
            assertThat(book.balance(8, 3).lockedUnits()).isEqualTo(200);
        }
    }
}
