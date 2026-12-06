package com.surprising.aeron.service.account;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.CorePositionMode;
import com.surprising.product.api.ProductLine;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 用户身份、版本和持仓模式的运行态值。 */
@Accessors(fluent = true, chain = false)
public final class UserAccount {
    @Getter private ProductLine productLine;
    @Getter private long userId;
    @Getter private long revision;
    @Getter private CorePositionMode positionMode;
    private final boolean laneOwned;
    private final boolean commandSlot;

    public UserAccount(long userId) {
        this(ProductLine.LINEAR_PERPETUAL, userId, 0, CorePositionMode.ONE_WAY);
    }

    public UserAccount(
            ProductLine productLine, long userId, long revision, CorePositionMode positionMode) {
        this(productLine, userId, revision, positionMode, false, false);
    }

    private UserAccount(
            ProductLine productLine,
            long userId,
            long revision,
            CorePositionMode positionMode,
            boolean laneOwned,
            boolean commandSlot) {
        validate(productLine, userId, revision, positionMode);
        this.productLine = productLine;
        this.userId = userId;
        this.revision = revision;
        this.positionMode = positionMode;
        this.laneOwned = laneOwned;
        this.commandSlot = commandSlot;
    }

    private static void validate(
            ProductLine productLine, long userId, long revision, CorePositionMode positionMode) {
        CoreGuards.rejectIf(
                productLine == null || userId <= 0 || revision < 0 || positionMode == null,
                "invalid runtime user");
    }

    public UserAccount laneValue() {
        return laneOwned
                ? this
                : new UserAccount(productLine, userId, revision, positionMode, true, false);
    }

    public UserAccount withState(long revision, CorePositionMode positionMode) {
        validate(productLine, userId, revision, positionMode);
        CoreGuards.rejectStateIf(commandSlot, "a user receipt cannot become account authority");
        if (!laneOwned) return new UserAccount(productLine, userId, revision, positionMode);
        this.revision = revision;
        this.positionMode = positionMode;
        return this;
    }

    public UserAccount publicationValue() {
        return !laneOwned && !commandSlot
                ? this
                : new UserAccount(productLine, userId, revision, positionMode);
    }

    public UserAccount copyIntoCommandSlot(UserAccount target) {
        if (target == null)
            return new UserAccount(productLine, userId, revision, positionMode, false, true);
        CoreGuards.rejectIf(!target.commandSlot, "user target is not a command cell");
        target.productLine = productLine;
        target.userId = userId;
        target.revision = revision;
        target.positionMode = positionMode;
        return target;
    }

    public void clearCommandSlot() {
        CoreGuards.rejectStateIf(!commandSlot, "only a user command cell may be cleared");
        productLine = null;
        userId = revision = 0;
        positionMode = null;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof UserAccount user
                && productLine == user.productLine
                && userId == user.userId
                && revision == user.revision
                && positionMode == user.positionMode;
    }

    @Override
    public int hashCode() {
        int hash = productLine == null ? 0 : productLine.hashCode();
        hash = 31 * hash + Long.hashCode(userId);
        hash = 31 * hash + Long.hashCode(revision);
        return 31 * hash + (positionMode == null ? 0 : positionMode.hashCode());
    }

    @Override
    public String toString() {
        return "UserAccount[productLine="
                + productLine
                + ", userId="
                + userId
                + ", revision="
                + revision
                + ", positionMode="
                + positionMode
                + "]";
    }
}
