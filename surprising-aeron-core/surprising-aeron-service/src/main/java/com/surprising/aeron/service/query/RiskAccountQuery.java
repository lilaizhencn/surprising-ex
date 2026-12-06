package com.surprising.aeron.service.query;

import com.surprising.aeron.model.CoreStateModels.AssetBalance;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.*;
import com.surprising.aeron.service.order.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/** 一次风险快照或 ADL 候选查询的线程交接对象：Owner 固定市场输入，Ledger 选择有界路由，各账户 Lane 读取自己的状态，最后完成的 Lane 合并并编码响应。 */
final class RiskAccountQuery
        extends java.util.concurrent.CompletableFuture<CoreQueryService.QueryResult>
        implements AccountLaneCommand, Function<AccountPartition, Void> {
    private final TradingCore owner;
    private final long commandCount, requestedUser;
    private long laneMask;
    private long[] users, positionKeys;
    private boolean accountsDispatched;
    private final String asset;
    private final int limit;
    private final MarketInputs markets;
    private final List<ArrayList<CoreRiskSnapshotView>> riskResults;
    private final List<ArrayList<CoreAdlCandidateView>> adlResults;
    private final CoreResultCode[] failures;
    private final AtomicLong completedLaneMask = new AtomicLong();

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
        int count = owner.accountBook().topology().accountLaneCount();
        failures = new CoreResultCode[count];
        riskResults = new ArrayList<>(count);
        adlResults = new ArrayList<>(count);
        for (int lane = 0; lane < count; lane++) {
            riskResults.add(new ArrayList<>());
            adlResults.add(new ArrayList<>(Math.min(limit, 64)));
        }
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
            for (long user : users)
                laneMask |= owner.accountBook().topology().accountLaneMask(user);
            if (laneMask == 0) complete(CoreQueryService.QueryResult.encoded(completedResponse()));
        } catch (QueryTooLargeException failure) {
            failRoutes(CoreResultCode.QUERY_RESPONSE_TOO_LARGE);
        } catch (IllegalArgumentException failure) {
            failRoutes(CoreResultCode.INVALID_COMMAND);
        }
    }

    private void failRoutes(CoreResultCode code) {
        complete(CoreQueryService.QueryResult.encoded(rejected(code)));
    }

    boolean dispatchAccounts() {
        if (accountsDispatched) return true;
        accountsDispatched = isDone() || owner.accountBook().dispatchAccountQuery(laneMask, this);
        return accountsDispatched;
    }

    @Override
    public void execute(AccountPartition lane) {
        try {
            owner.accountBook().readAccountLane(lane, this);
        } catch (QueryTooLargeException failure) {
            failures[lane.laneId()] = CoreResultCode.QUERY_RESPONSE_TOO_LARGE;
        } catch (IllegalArgumentException failure) {
            failures[lane.laneId()] = CoreResultCode.INVALID_COMMAND;
        }
        long bit = 1L << lane.laneId();
        long previous, complete;
        do {
            previous = completedLaneMask.get();
            complete = previous | bit;
            CoreGuards.rejectStateIf((previous & bit) != 0, "risk query Lane completed twice");
        } while (!completedLaneMask.compareAndSet(previous, complete));
        if (complete != laneMask) return;
        CoreResponse response;
        try {
            response = completedResponse();
        } catch (QueryTooLargeException failure) {
            response = rejected(CoreResultCode.QUERY_RESPONSE_TOO_LARGE);
        } catch (IllegalArgumentException failure) {
            response = rejected(CoreResultCode.INVALID_COMMAND);
        }
        complete(CoreQueryService.QueryResult.encoded(response));
    }

    @Override
    public Void apply(AccountPartition lane) {
        var topology = owner.accountBook().topology();
        if (positionKeys == null) {
            var result = riskResults.get(lane.laneId());
            for (long user : users) {
                if (topology.accountLaneId(user) != lane.laneId()) continue;
                var rows =
                        RiskQueries.userSnapshots(
                                owner.accountBook(), owner.identities(), user, markets);
                if (result.size() + rows.size() > OperationalQueries.MAX_QUERY_ENTITIES)
                    throw new QueryTooLargeException();
                result.addAll(rows);
            }
        } else {
            var result = adlResults.get(lane.laneId());
            for (int index = 0; index < users.length; index++) {
                if (topology.accountLaneId(users[index]) != lane.laneId()) continue;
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
        for (CoreResultCode failure : failures) if (failure != null) return rejected(failure);
        byte[] encoded;
        if (positionKeys == null) {
            int count = 0;
            for (var rows : riskResults) count = Math.addExact(count, rows.size());
            if (count > OperationalQueries.MAX_QUERY_ENTITIES) throw new QueryTooLargeException();
            var result = new ArrayList<CoreRiskSnapshotView>(count);
            for (var rows : riskResults) result.addAll(rows);
            result.sort(
                    Comparator.comparingLong(CoreRiskSnapshotView::userId)
                            .thenComparing(CoreRiskSnapshotView::instrumentId)
                            // 用户及币对相同时用于比较持仓腿枚举顺序的风险快照项。
                            .thenComparingInt(value -> value.positionSide().ordinal()));
            encoded = CoreRiskQueryCodec.encode(result);
        } else
            encoded =
                    CoreAdlQueryCodec.encodeCandidates(
                            RiskQueries.mergeAdlCandidates(adlResults, limit));
        return new CoreResponse(ResponseStatus.OK, commandCount, encoded);
    }

    private CoreResponse rejected(CoreResultCode code) {
        return new CoreResponse(
                ResponseStatus.REJECTED, ResponseStatus.REJECTED, code, commandCount);
    }
}
