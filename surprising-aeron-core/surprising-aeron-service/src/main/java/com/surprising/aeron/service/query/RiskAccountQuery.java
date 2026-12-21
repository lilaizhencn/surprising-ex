package com.surprising.aeron.service.query;

import com.surprising.aeron.model.CoreStateModels.AssetBalance;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.*;
import com.surprising.aeron.service.order.*;
import java.util.*;
import java.util.function.Function;

/** 按已捕获的市场输入查询风险快照或 ADL 候选。 */
final class RiskAccountQuery
        extends java.util.concurrent.CompletableFuture<CoreQueryService.QueryResult>
        implements AccountTask, Function<AccountState, Void> {
    private final TradingCore owner;
    private final long commandCount, requestedUser;
    private long[] users, positionKeys;
    private final String asset;
    private final int limit;
    private final MarketInputs markets;
    private final ArrayList<CoreRiskSnapshotView> riskResults;
    private final ArrayList<CoreAdlCandidateView> adlResults;

    static RiskAccountQuery prepare(TradingCore owner, CoreMessage message) {
        String asset = null;
        int limit = 0;
        if (message.header().messageType() != CoreMessageType.RISK_STATE_QUERY) {
            var query = CoreAdlQueryCodec.decodeQuery(message.payloadUnsafe());
            asset = AssetBalance.normalizeAsset(query.asset());
            limit = query.limit();
        }
        return new RiskAccountQuery(
                owner,
                owner.appliedCommandCount(),
                message.header().userId(),
                asset,
                limit,
                MarketInputs.capture(
                        owner.accountBook(),
                        owner.identities(),
                        owner.accountBook().instrumentIdsForQuery()));
    }

    private RiskAccountQuery(
            TradingCore owner,
            long commandCount,
            long requestedUser,
            String asset,
            int limit,
            MarketInputs markets) {
        this.owner = owner;
        this.commandCount = commandCount;
        this.requestedUser = requestedUser;
        this.asset = asset;
        this.limit = limit;
        this.markets = markets;
        riskResults = new ArrayList<>();
        adlResults = new ArrayList<>(Math.min(limit, 64));
        resolveRoutes();
    }

    private void resolveRoutes() {
        try {
            if (asset == null) {
                users =
                        owner.positionUserIndex()
                                .riskQueryUserIds(requestedUser, OperationalQueries.MAX_INDEX_SCAN);
            } else {
                var routes =
                        owner.adlPositionIndex()
                                .positions(asset, OperationalQueries.MAX_INDEX_SCAN);
                users = new long[routes.size()];
                positionKeys = new long[routes.size()];
                int index = 0;
                for (var route : routes) {
                    users[index] = route.userId();
                    positionKeys[index++] =
                            com.surprising.aeron.service.core.identity.IdIndex.positionIdentityKey(
                                    route.userId(), route.instrumentId(), route.positionSide());
                }
            }
            if (users.length == 0)
                complete(CoreQueryService.QueryResult.encoded(completedResponse()));
        } catch (QueryTooLargeException failure) {
            failRoutes(CoreResultCode.QUERY_RESPONSE_TOO_LARGE);
        } catch (IllegalArgumentException failure) {
            failRoutes(CoreResultCode.INVALID_COMMAND);
        }
    }

    private void failRoutes(CoreResultCode code) {
        complete(CoreQueryService.QueryResult.encoded(rejected(code)));
    }

    @Override
    public void execute(AccountState lane) {
        if (isDone()) return;
        CoreResponse response;
        try {
            owner.accountBook().readAccountLane(lane, this);
            response = completedResponse();
        } catch (QueryTooLargeException failure) {
            response = rejected(CoreResultCode.QUERY_RESPONSE_TOO_LARGE);
        } catch (IllegalArgumentException failure) {
            response = rejected(CoreResultCode.INVALID_COMMAND);
        }
        complete(CoreQueryService.QueryResult.encoded(response));
    }

    @Override
    public Void apply(AccountState lane) {

        if (positionKeys == null) {
            var result = riskResults;
            for (long user : users) {
                AccountBook.requireUserId(user);
                var rows =
                        RiskQueries.userSnapshots(
                                owner.accountBook(), owner.identities(), user, markets);
                if (result.size() + rows.size() > OperationalQueries.MAX_QUERY_ENTITIES)
                    throw new QueryTooLargeException();
                result.addAll(rows);
            }
        } else {
            var result = adlResults;
            for (int index = 0; index < users.length; index++) {
                AccountBook.requireUserId(users[index]);
                var candidate =
                        RiskQueries.adlCandidate(
                                owner.accountBook(),
                                owner.identities(),
                                users[index],
                                positionKeys[index],
                                asset,
                                markets);
                if (candidate != null) RiskQueries.addAdlCandidate(result, candidate, limit);
            }
        }
        return null;
    }

    CoreResponse completedResponse() {
        byte[] encoded;
        if (positionKeys == null) {
            var result = riskResults;
            result.sort(
                    Comparator.comparingLong(CoreRiskSnapshotView::userId)
                            .thenComparing(CoreRiskSnapshotView::instrumentId)
                            // 用户及币对相同时用于比较持仓腿枚举顺序的风险快照项。
                            .thenComparingInt(value -> value.positionSide().ordinal()));
            encoded = CoreRiskQueryCodec.encode(result);
        } else encoded = CoreAdlQueryCodec.encodeCandidates(adlResults);
        return new CoreResponse(ResponseStatus.OK, commandCount, encoded);
    }

    private CoreResponse rejected(CoreResultCode code) {
        return new CoreResponse(
                ResponseStatus.REJECTED, ResponseStatus.REJECTED, code, commandCount);
    }
}
