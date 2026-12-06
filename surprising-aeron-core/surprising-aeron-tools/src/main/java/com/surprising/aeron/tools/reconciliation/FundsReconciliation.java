package com.surprising.aeron.tools.reconciliation;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.stream.*;

final class FundsReconciliation {
    private static final byte[] EMPTY_HASH = new byte[32];
    private static final Set<Metric> ACCOUNT_METRICS =
            EnumSet.of(
                    Metric.AVAILABLE,
                    Metric.LOCKED,
                    Metric.RESERVATION,
                    Metric.POSITION_QUANTITY,
                    Metric.POSITION_MARGIN,
                    Metric.REALIZED_PNL);
    private static final Set<Metric> TREASURY_METRICS =
            EnumSet.of(
                    Metric.TREASURY_FEES,
                    Metric.TREASURY_INSURANCE,
                    Metric.TREASURY_DEFICIT,
                    Metric.TREASURY_LIQUIDATION_FEES,
                    Metric.TREASURY_FUNDING_RESIDUAL,
                    Metric.TREASURY_ROUNDING_RESIDUAL,
                    Metric.TREASURY_CLEARING_PNL);
    private static final Set<Metric> FLOW_METRICS =
            EnumSet.of(
                    Metric.FEE, Metric.FUNDING, Metric.LIQUIDATION, Metric.INSURANCE, Metric.ADL);

    private FundsReconciliation() {}

    static Result reconcile(Config config, QueryGateway gateway) {
        CoreGuards.rejectIf(config == null || gateway == null, "config and gateway are required");
        Progress progress = Progress.load(config);
        if (progress.phase == Phase.DONE) progress = new Progress();
        processAccounts(config, gateway, progress, Role.USER, config.users);
        processAccounts(config, gateway, progress, Role.MAKER, config.makers);
        if (progress.phase == Phase.TREASURY) processSystemFunds(config, gateway, progress);
        if (config.productLine == ProductLine.SPOT && progress.phase == Phase.INSURANCE) {
            progress.phase = Phase.VALIDATE;
            progress.save(config);
        }
        if (progress.phase == Phase.INSURANCE) {
            processLiquidation(
                    config, gateway, progress, CoreLiquidationWorkView.Purpose.INSURANCE);
        }
        if (progress.phase == Phase.ADL) {
            processLiquidation(config, gateway, progress, CoreLiquidationWorkView.Purpose.ADL);
        }
        validateFinal(config, progress);
        progress.phase = Phase.DONE;
        progress.save(config);
        return progress.result(config);
    }

    private static void processAccounts(
            Config config, QueryGateway gateway, Progress progress, Role role, UserRanges ranges) {
        Phase wanted = role == Role.USER ? Phase.USERS : Phase.MAKERS;
        if (progress.phase.ordinal() > wanted.ordinal()) return;
        CoreGuards.rejectStateIf(
                progress.phase != wanted, () -> "invalid reconciliation phase " + progress.phase);
        long index = role == Role.USER ? progress.userIndex : progress.makerIndex;
        Iterator<Long> users = ranges.iterator(index);
        while (users.hasNext()) {
            long userId = users.next();
            CoreResponse userResponse =
                    checked(
                            gateway,
                            progress,
                            CoreMessageType.USER_STATE_QUERY,
                            userId,
                            new byte[0]);
            CoreUserStateView state = CoreStateQueryCodec.decodeUserState(userResponse.data());
            CoreGuards.rejectStateIf(
                    state.productLine() != config.productLine || state.userId() != userId,
                    () -> "user state identity mismatch user=" + userId);
            CoreResponse riskResponse =
                    checked(
                            gateway,
                            progress,
                            CoreMessageType.RISK_STATE_QUERY,
                            userId,
                            new byte[0]);
            CoreRiskQueryCodec.decode(riskResponse.data());
            validateAccount(config, progress, role, state);
            progress.stateHash =
                    chained(
                            progress.stateHash,
                            canonicalQuery(role.name(), userId, userResponse.data()));
            progress.stateHash =
                    chained(
                            progress.stateHash,
                            canonicalQuery("RISK", userId, riskResponse.data()));
            index = Math.incrementExact(index);
            if (role == Role.USER) {
                progress.userIndex = index;
            } else progress.makerIndex = index;
            progress.save(config);
        }
        progress.phase = role == Role.USER ? Phase.MAKERS : Phase.TREASURY;
        progress.save(config);
    }

    private static void validateAccount(
            Config config, Progress progress, Role role, CoreUserStateView state) {
        Map<StateKey, Long> actual = new HashMap<>();
        for (var balance : state.balances()) {
            String asset = normalized(balance.asset(), "balance asset");
            requireExpectedAsset(config, asset);
            CoreGuards.rejectStateIf(
                    balance.availableUnits() < 0 || balance.lockedUnits() < 0,
                    () -> "negative balance user=" + state.userId() + " asset=" + asset);
            putUnique(
                    actual,
                    new StateKey(role, state.userId(), asset, "-", Metric.AVAILABLE),
                    balance.availableUnits());
            putUnique(
                    actual,
                    new StateKey(role, state.userId(), asset, "-", Metric.LOCKED),
                    balance.lockedUnits());
            merge(
                    progress.funds,
                    asset,
                    Math.addExact(balance.availableUnits(), balance.lockedUnits()));
        }
        for (var reservation : state.reservations()) {
            String asset = normalized(reservation.asset(), "reservation asset");
            requireExpectedAsset(config, asset);
            CoreGuards.rejectStateIf(
                    reservation.reservedUnits() < 0
                            || reservation.releasedUnits() < 0
                            || reservation.consumedUnits() < 0,
                    () -> "negative reservation order=" + reservation.orderId());
            long remaining =
                    Math.subtractExact(
                            Math.subtractExact(
                                    reservation.reservedUnits(), reservation.releasedUnits()),
                            reservation.consumedUnits());
            CoreGuards.rejectStateIf(
                    remaining < 0,
                    () -> "over-released reservation order=" + reservation.orderId());
            merge(
                    actual,
                    new StateKey(role, state.userId(), asset, "-", Metric.RESERVATION),
                    remaining);
        }
        for (var position : state.positions()) {
            String asset = normalized(position.marginAsset(), "position asset");
            String instrumentId = normalized(position.instrumentId(), "position instrumentId");
            requireExpectedAsset(config, asset);
            merge(
                    actual,
                    new StateKey(
                            role, state.userId(), asset, instrumentId, Metric.POSITION_QUANTITY),
                    position.signedQuantitySteps());
            merge(
                    actual,
                    new StateKey(role, state.userId(), asset, instrumentId, Metric.POSITION_MARGIN),
                    position.positionMarginUnits());
            merge(
                    actual,
                    new StateKey(role, state.userId(), asset, instrumentId, Metric.REALIZED_PNL),
                    position.realizedPnlUnits());
        }
        compareExact(
                "account user=" + state.userId() + " role=" + role,
                config.ledger.accountState(role, state.userId()),
                actual);
    }

    private static void processSystemFunds(Config config, QueryGateway gateway, Progress progress) {
        CoreResponse response =
                checked(gateway, progress, CoreMessageType.TREASURY_STATE_QUERY, 0, new byte[0]);
        Map<StateKey, Long> actual = new HashMap<>();
        for (var systemFunds : CoreStateQueryCodec.decodeTreasuryState(response.data())) {
            String asset = normalized(systemFunds.asset(), "treasury asset");
            requireExpectedAsset(config, asset);
            putUnique(
                    actual,
                    StateKey.systemFunds(asset, Metric.TREASURY_FEES),
                    systemFunds.feeBalanceUnits());
            putUnique(
                    actual,
                    StateKey.systemFunds(asset, Metric.TREASURY_INSURANCE),
                    systemFunds.insuranceBalanceUnits());
            putUnique(
                    actual,
                    StateKey.systemFunds(asset, Metric.TREASURY_DEFICIT),
                    systemFunds.insuranceDeficitUnits());
            putUnique(
                    actual,
                    StateKey.systemFunds(asset, Metric.TREASURY_LIQUIDATION_FEES),
                    systemFunds.liquidationFeeBalanceUnits());
            putUnique(
                    actual,
                    StateKey.systemFunds(asset, Metric.TREASURY_FUNDING_RESIDUAL),
                    systemFunds.fundingResidualBalanceUnits());
            putUnique(
                    actual,
                    StateKey.systemFunds(asset, Metric.TREASURY_ROUNDING_RESIDUAL),
                    systemFunds.roundingResidualBalanceUnits());
            putUnique(
                    actual,
                    StateKey.systemFunds(asset, Metric.TREASURY_CLEARING_PNL),
                    systemFunds.clearingPnlBalanceUnits());
            long economic =
                    Math.subtractExact(
                            Math.addExact(
                                    Math.addExact(
                                            Math.addExact(
                                                    Math.addExact(
                                                            systemFunds.feeBalanceUnits(),
                                                            systemFunds.insuranceBalanceUnits()),
                                                    systemFunds.liquidationFeeBalanceUnits()),
                                            systemFunds.fundingResidualBalanceUnits()),
                                    systemFunds.roundingResidualBalanceUnits()),
                            systemFunds.insuranceDeficitUnits());
            economic = Math.addExact(economic, systemFunds.clearingPnlBalanceUnits());
            merge(progress.funds, asset, economic);
        }
        compareExact("Treasury", config.ledger.treasuryState(), actual);
        progress.stateHash =
                chained(progress.stateHash, canonicalQuery("TREASURY", 0, response.data()));
        progress.phase = Phase.INSURANCE;
        progress.save(config);
    }

    private static void processLiquidation(
            Config config,
            QueryGateway gateway,
            Progress progress,
            CoreLiquidationWorkView.Purpose purpose) {
        if (!progress.liquidationPurposeStarted) {
            progress.stateHash =
                    chained(
                            progress.stateHash,
                            canonicalQuery("LIQUIDATION_PURPOSE", purpose.ordinal(), new byte[0]));
            progress.liquidationPurposeStarted = true;
            progress.save(config);
        }
        while (true) {
            CoreGuards.rejectStateIf(
                    progress.liquidationPages >= config.maxLiquidationPages,
                    () ->
                            "liquidation pagination exceeded max pages="
                                    + config.maxLiquidationPages);
            byte[] payload =
                    CoreLiquidationWorkCodec.encodeQuery(
                            config.productLine,
                            purpose,
                            progress.liquidationCursor,
                            config.liquidationPageSize,
                            1_048_576);
            CoreResponse response =
                    checked(gateway, progress, CoreMessageType.LIQUIDATION_WORK_QUERY, 0, payload);
            CoreLiquidationWorkView page = CoreLiquidationWorkCodec.decodeWork(response.data());
            CoreGuards.rejectStateIf(
                    page.productLine() != config.productLine, "liquidation product line mismatch");
            CoreGuards.rejectStateIf(
                    !page.actions().isEmpty() || page.riskScanPending(),
                    () ->
                            "resolution query returned unrelated liquidation work purpose="
                                    + purpose);
            CoreGuards.rejectStateIf(
                    !page.complete()
                            && page.nextCursorLiquidationId() <= progress.liquidationCursor,
                    () ->
                            "liquidation cursor did not advance purpose="
                                    + purpose
                                    + " cursor="
                                    + progress.liquidationCursor);
            long lastResolutionId = progress.liquidationCursor;
            for (var resolution : page.resolutions()) {
                CoreGuards.rejectStateIf(
                        resolution.purpose() != purpose
                                || resolution.liquidationId() <= lastResolutionId,
                        () ->
                                "invalid or repeated liquidation resolution id="
                                        + resolution.liquidationId());
                lastResolutionId = resolution.liquidationId();
                String asset = normalized(resolution.asset(), "liquidation asset");
                requireExpectedAsset(config, asset);
                Metric metric =
                        purpose == CoreLiquidationWorkView.Purpose.INSURANCE
                                ? Metric.LIQUIDATION_INSURANCE
                                : Metric.LIQUIDATION_ADL;
                merge(
                        progress.liquidation,
                        new StateKey(Role.TREASURY, 0, asset, "-", metric),
                        resolution.deficitUnits());
                merge(progress.funds, asset, resolution.deficitUnits());
                progress.stateHash =
                        chained(
                                progress.stateHash,
                                CoreLiquidationWorkCodec.encodeWork(
                                        new CoreLiquidationWorkView(
                                                config.productLine,
                                                0,
                                                true,
                                                null,
                                                List.of(),
                                                List.of(resolution))));
            }
            CoreGuards.rejectStateIf(
                    page.nextCursorLiquidationId() < lastResolutionId,
                    () -> "liquidation cursor precedes page data purpose=" + purpose);
            progress.liquidationPages = Math.incrementExact(progress.liquidationPages);
            progress.liquidationCursor = page.nextCursorLiquidationId();
            progress.save(config);
            if (page.complete()) break;
        }
        progress.liquidationCursor = 0;
        progress.liquidationPurposeStarted = false;
        progress.phase =
                purpose == CoreLiquidationWorkView.Purpose.INSURANCE ? Phase.ADL : Phase.VALIDATE;
        progress.save(config);
    }

    private static CoreResponse checked(
            QueryGateway gateway,
            Progress progress,
            CoreMessageType type,
            long userId,
            byte[] payload) {
        CoreResponse response = gateway.query(type, userId, payload);
        CoreGuards.rejectStateIf(
                response == null || response.status() != ResponseStatus.OK,
                () ->
                        type
                                + " failed user="
                                + userId
                                + " result="
                                + (response == null ? "null" : response.resultCode()));
        CoreResponse hashResponse =
                gateway.query(CoreMessageType.BUSINESS_STATE_HASH_QUERY, 0, new byte[0]);
        CoreGuards.rejectStateIf(
                hashResponse == null || hashResponse.status() != ResponseStatus.OK,
                "business state hash query failed");
        long stateHash =
                com.surprising.aeron.protocol.CoreStateQueryCodec.decodeStateHash(
                        hashResponse.data());
        CoreGuards.rejectStateIf(
                progress.coreHashSeen && progress.coreStateHash != stateHash,
                () ->
                        "Core state hash changed during checkpoint expected="
                                + progress.coreStateHash
                                + " actual="
                                + stateHash);
        progress.coreHashSeen = true;
        progress.coreStateHash = stateHash;
        return response;
    }

    private static void validateFinal(Config config, Progress progress) {
        CoreGuards.rejectStateIf(
                progress.phase != Phase.VALIDATE, "reconciliation did not reach validation");
        compareExact("liquidation", config.ledger.liquidationState(), progress.liquidation);
        for (String asset : config.ledger.assets) {
            long expected = config.ledger.expectedFunds(asset);
            long actual = progress.funds.getOrDefault(asset, 0L);
            long difference = Math.subtractExact(actual, expected);
            CoreGuards.rejectStateIf(
                    difference != 0,
                    () -> "funds mismatch asset=" + asset + " difference=" + difference);
        }
        Set<String> actualAssets = new TreeSet<>(progress.funds.keySet());
        CoreGuards.rejectStateIf(
                !actualAssets.equals(config.ledger.assets),
                () ->
                        "unexpected assets expected="
                                + config.ledger.assets
                                + " actual="
                                + actualAssets);
        config.ledger.requireFlowConservation();
    }

    private static void requireExpectedAsset(Config config, String asset) {
        CoreGuards.rejectStateIf(
                !config.ledger.assets.contains(asset),
                () -> "unexpected assets expected=" + config.ledger.assets + " actual=" + asset);
    }

    private static void compareExact(
            String label, Map<StateKey, Long> expected, Map<StateKey, Long> actual) {
        Set<StateKey> expectedKeys = new TreeSet<>(expected.keySet());
        Set<StateKey> actualKeys = new TreeSet<>(actual.keySet());
        CoreGuards.rejectStateIf(
                !actualKeys.equals(expectedKeys),
                () ->
                        label
                                + " state key set mismatch expected="
                                + expectedKeys
                                + " actual="
                                + actualKeys);
        for (StateKey key : expectedKeys) {
            long difference =
                    Math.subtractExact(
                            actual.getOrDefault(key, 0L), expected.getOrDefault(key, 0L));
            CoreGuards.rejectStateIf(
                    difference != 0,
                    () ->
                            label
                                    + " metric="
                                    + key.metric
                                    + " asset="
                                    + key.asset
                                    + " instrumentId="
                                    + key.instrumentId
                                    + " difference="
                                    + difference);
        }
    }

    private static byte[] canonicalQuery(String type, long id, byte[] data) {
        byte[] name = type.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(
                        Integer.BYTES + name.length + Long.BYTES + Integer.BYTES + data.length)
                .putInt(name.length)
                .put(name)
                .putLong(id)
                .putInt(data.length)
                .put(data)
                .array();
    }

    private static byte[] chained(byte[] previous, byte[] value) {
        MessageDigest digest = sha256();
        digest.update(previous);
        digest.update(value);
        return digest.digest();
    }

    private static String hashFunds(Map<String, Long> funds) {
        MessageDigest digest = sha256();
        new TreeMap<>(funds)
                .forEach((asset, amount) -> {
                    byte[] bytes = asset.getBytes(StandardCharsets.UTF_8);
                    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                    digest.update(bytes);
                    digest.update(ByteBuffer.allocate(Long.BYTES).putLong(amount).array());
                });
        return hex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(bytes);
    }

    private static byte[] unhex(String value) {
        byte[] bytes = java.util.HexFormat.of().parseHex(value);
        CoreGuards.rejectIf(bytes.length != EMPTY_HASH.length, "invalid checkpoint hash");
        return bytes;
    }

    private static String normalized(String value, String label) {
        CoreGuards.rejectIf(CoreGuards.isBlank(value), () -> label + " is required");
        return value.trim().toUpperCase(Locale.ROOT);
    }

    private static <K> void merge(Map<K, Long> values, K key, long amount) {
        values.merge(key, amount, Math::addExact);
    }

    private static <K> void putUnique(Map<K, Long> values, K key, long amount) {
        CoreGuards.rejectStateIf(
                values.putIfAbsent(key, amount) != null, "duplicate state key " + key);
    }

    interface QueryGateway {
        CoreResponse query(CoreMessageType type, long userId, byte[] payload);
    }

    record Config(
            ProductLine productLine,
            UserRanges users,
            UserRanges makers,
            Ledger ledger,
            int liquidationPageSize,
            int maxLiquidationPages,
            Path checkpoint) {
        Config {
            CoreGuards.rejectIf(productLine == null, "product line is required");
            CoreGuards.rejectIf(
                    users == null || makers == null || ledger == null,
                    "ranges and ledger are required");
            CoreGuards.rejectIf(
                    liquidationPageSize < 1
                            || liquidationPageSize > 1_000
                            || maxLiquidationPages < 1,
                    "invalid liquidation bounds");
            CoreGuards.rejectIf(users.overlaps(makers), "user/maker overlap");
            ledger.requireCoverage(Role.USER, users);
            ledger.requireCoverage(Role.MAKER, makers);
        }

        String fingerprint() {
            MessageDigest digest = sha256();
            digest.update(productLine.name().getBytes(StandardCharsets.UTF_8));
            digest.update(users.canonical().getBytes(StandardCharsets.UTF_8));
            digest.update(makers.canonical().getBytes(StandardCharsets.UTF_8));
            digest.update(ledger.fingerprint.getBytes(StandardCharsets.UTF_8));
            digest.update(
                    ByteBuffer.allocate(Integer.BYTES * 2)
                            .putInt(liquidationPageSize)
                            .putInt(maxLiquidationPages)
                            .array());
            return hex(digest.digest());
        }
    }

    record Result(
            long userCount,
            long makerCount,
            int liquidationPages,
            long coreStateHash,
            String stateHash,
            String fundsHash,
            long fundsDifference,
            Set<String> assets) {}

    enum Role {
        USER,
        MAKER,
        TREASURY
    }

    enum Metric {
        AVAILABLE,
        LOCKED,
        RESERVATION,
        POSITION_QUANTITY,
        POSITION_MARGIN,
        REALIZED_PNL,
        TREASURY_FEES,
        TREASURY_INSURANCE,
        TREASURY_DEFICIT,
        TREASURY_LIQUIDATION_FEES,
        TREASURY_FUNDING_RESIDUAL,
        TREASURY_ROUNDING_RESIDUAL,
        TREASURY_CLEARING_PNL,
        LIQUIDATION_INSURANCE,
        LIQUIDATION_ADL,
        FEE,
        FUNDING,
        LIQUIDATION,
        INSURANCE,
        ADL
    }

    enum Phase {
        USERS,
        MAKERS,
        TREASURY,
        INSURANCE,
        ADL,
        VALIDATE,
        DONE
    }

    record StateKey(Role role, long userId, String asset, String instrumentId, Metric metric)
            implements Comparable<StateKey> {
        static StateKey systemFunds(String asset, Metric metric) {
            return new StateKey(Role.TREASURY, 0, asset, "-", metric);
        }

        @Override
        public int compareTo(StateKey other) {
            int value = role.compareTo(other.role);
            if (value == 0) value = Long.compare(userId, other.userId);
            if (value == 0) value = asset.compareTo(other.asset);
            if (value == 0) value = instrumentId.compareTo(other.instrumentId);
            if (value == 0) value = metric.compareTo(other.metric);
            return value;
        }

        String encoded() {
            return role + "|" + userId + "|" + asset + "|" + instrumentId + "|" + metric;
        }

        static StateKey decode(String value) {
            String[] fields = value.split("\\|", -1);
            CoreGuards.rejectIf(fields.length != 5, "invalid checkpoint state key");
            return new StateKey(
                    Role.valueOf(fields[0]),
                    Long.parseLong(fields[1]),
                    fields[2],
                    fields[3],
                    Metric.valueOf(fields[4]));
        }
    }

    private record AccountKey(Role role, long userId) {}

    static final class Ledger {
        private final Map<StateKey, Long> values;
        private final Map<AccountKey, Map<StateKey, Long>> accounts;
        private final Set<AccountKey> coveredAccounts;
        private final Set<String> assets;
        private final String fingerprint;

        private Ledger(Map<StateKey, Long> values) {
            this.values = Map.copyOf(values);
            Map<AccountKey, Map<StateKey, Long>> accountIndex = new HashMap<>();
            Set<AccountKey> coverage =
                    new TreeSet<>((left, right) -> {
                        int value = left.role.compareTo(right.role);
                        return value == 0 ? Long.compare(left.userId, right.userId) : value;
                    });
            values.forEach((key, amount) -> {
                if (key.role != Role.TREASURY) coverage.add(new AccountKey(key.role, key.userId));
                if (ACCOUNT_METRICS.contains(key.metric)) {
                    accountIndex
                            .computeIfAbsent(
                                    new AccountKey(key.role, key.userId),
                                    ignored -> new HashMap<>())
                            .put(key, amount);
                }
            });
            Map<AccountKey, Map<StateKey, Long>> immutableIndex = new HashMap<>();
            accountIndex.forEach((key, state) -> immutableIndex.put(key, Map.copyOf(state)));
            this.accounts = Map.copyOf(immutableIndex);
            this.coveredAccounts = Set.copyOf(coverage);
            TreeSet<String> foundAssets = new TreeSet<>();
            values.keySet().forEach(key -> foundAssets.add(key.asset));
            this.assets = Set.copyOf(foundAssets);
            MessageDigest digest = sha256();
            new TreeMap<>(values)
                    .forEach((key, amount) -> {
                        digest.update(key.encoded().getBytes(StandardCharsets.UTF_8));
                        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(amount).array());
                    });
            this.fingerprint = hex(digest.digest());
        }

        static Ledger read(Path path) {
            CoreGuards.rejectIf(path == null, "ledger path is required");
            Map<StateKey, Long> values = new HashMap<>();
            try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                String line;
                int lineNumber = 0;
                while ((line = reader.readLine()) != null) {
                    lineNumber++;
                    parseLine(values, line, lineNumber);
                }
            } catch (IOException exception) {
                throw new IllegalStateException("failed to read ledger " + path, exception);
            }
            return completed(values);
        }

        static Ledger parse(List<String> lines) {
            CoreGuards.rejectIf(lines == null, "ledger lines are required");
            Map<StateKey, Long> values = new HashMap<>();
            for (int index = 0; index < lines.size(); index++)
                parseLine(values, lines.get(index), index + 1);
            return completed(values);
        }

        private static Ledger completed(Map<StateKey, Long> values) {
            CoreGuards.rejectIf(values.isEmpty(), "ledger is empty");
            return new Ledger(values);
        }

        private static void parseLine(Map<StateKey, Long> values, String line, int lineNumber) {
            if (CoreGuards.isBlank(line)) throw malformed(lineNumber, "blank row");
            String[] fields = line.split("\\t", -1);
            if (fields.length != 7) throw malformed(lineNumber, "expected 7 tab-separated fields");
            try {
                String kind = fields[0].trim().toUpperCase(Locale.ROOT);
                if (!kind.equals("SEED") && !kind.equals("OPERATION")) {
                    throw malformed(lineNumber, "kind must be SEED or OPERATION");
                }
                Role role = Role.valueOf(fields[1].trim().toUpperCase(Locale.ROOT));
                long userId = Long.parseLong(fields[2]);
                if ((role == Role.TREASURY) != (userId == 0) || userId < 0) {
                    throw malformed(lineNumber, "invalid role/userId");
                }
                String asset = normalized(fields[3], "asset");
                String instrumentId =
                        fields[4].equals("-") ? "-" : normalized(fields[4], "instrumentId");
                Metric metric = Metric.valueOf(fields[5].trim().toUpperCase(Locale.ROOT));
                long delta = Long.parseLong(fields[6]);
                validateMetric(role, instrumentId, metric, lineNumber);
                merge(values, new StateKey(role, userId, asset, instrumentId, metric), delta);
            } catch (IllegalArgumentException exception) {
                if (exception.getMessage() != null
                        && exception.getMessage().startsWith("invalid ledger line")) {
                    throw exception;
                }
                throw malformed(lineNumber, exception.getMessage());
            }
        }

        private static void validateMetric(
                Role role, String instrumentId, Metric metric, int lineNumber) {
            if (ACCOUNT_METRICS.contains(metric) && role == Role.TREASURY) {
                throw malformed(lineNumber, "account metric requires USER or MAKER");
            }
            if ((metric == Metric.POSITION_QUANTITY
                            || metric == Metric.POSITION_MARGIN
                            || metric == Metric.REALIZED_PNL)
                    == instrumentId.equals("-")) {
                throw malformed(
                        lineNumber,
                        "position metrics require a instrumentId and other metrics require '-'");
            }
            if ((TREASURY_METRICS.contains(metric)
                            || metric == Metric.LIQUIDATION_INSURANCE
                            || metric == Metric.LIQUIDATION_ADL)
                    && role != Role.TREASURY) {
                throw malformed(lineNumber, "Treasury metric requires TREASURY role");
            }
        }

        private static IllegalArgumentException malformed(int lineNumber, String reason) {
            return new IllegalArgumentException(
                    "invalid ledger line " + lineNumber + ": " + reason);
        }

        Map<StateKey, Long> accountState(Role role, long userId) {
            return accounts.getOrDefault(new AccountKey(role, userId), Map.of());
        }

        Map<StateKey, Long> treasuryState() {
            Map<StateKey, Long> result = new HashMap<>();
            values.forEach((key, amount) -> {
                if (TREASURY_METRICS.contains(key.metric)) result.put(key, amount);
            });
            return result;
        }

        Map<StateKey, Long> liquidationState() {
            Map<StateKey, Long> result = new HashMap<>();
            values.forEach((key, amount) -> {
                if (key.metric == Metric.LIQUIDATION_INSURANCE
                        || key.metric == Metric.LIQUIDATION_ADL) {
                    result.put(key, amount);
                }
            });
            return result;
        }

        long expectedFunds(String asset) {
            long total = 0;
            for (var entry : values.entrySet()) {
                StateKey key = entry.getKey();
                if (!key.asset.equals(asset)) continue;
                long amount = entry.getValue();
                if (key.metric == Metric.AVAILABLE
                        || key.metric == Metric.LOCKED
                        || key.metric == Metric.TREASURY_FEES
                        || key.metric == Metric.TREASURY_INSURANCE
                        || key.metric == Metric.TREASURY_LIQUIDATION_FEES
                        || key.metric == Metric.TREASURY_FUNDING_RESIDUAL
                        || key.metric == Metric.TREASURY_ROUNDING_RESIDUAL
                        || key.metric == Metric.TREASURY_CLEARING_PNL
                        || key.metric == Metric.LIQUIDATION_INSURANCE
                        || key.metric == Metric.LIQUIDATION_ADL) {
                    total = Math.addExact(total, amount);
                } else if (key.metric == Metric.TREASURY_DEFICIT) {
                    total = Math.subtractExact(total, amount);
                }
            }
            return total;
        }

        void requireCoverage(Role role, UserRanges ranges) {
            long covered = 0;
            for (AccountKey account : coveredAccounts) {
                if (account.role != role) continue;
                CoreGuards.rejectIf(
                        !ranges.contains(account.userId),
                        () -> "ledger has out-of-range " + role + " user=" + account.userId);
                covered = Math.incrementExact(covered);
            }
            if (covered != ranges.size)
                throw new IllegalArgumentException(
                        "ledger missing "
                                + role
                                + " accounts expected="
                                + ranges.size
                                + " actual="
                                + covered);
        }

        void requireFlowConservation() {
            Map<String, Long> flows = new HashMap<>();
            values.forEach((key, amount) -> {
                if (FLOW_METRICS.contains(key.metric))
                    merge(flows, key.asset + '|' + key.metric, amount);
            });
            flows.forEach((key, amount) -> {
                CoreGuards.rejectStateIf(
                        amount != 0,
                        () -> "ledger flow is not conserved " + key + " difference=" + amount);
            });
        }
    }

    static final class UserRanges implements Iterable<Long> {
        private final List<Range> ranges;
        private final long size;

        private UserRanges(List<Range> ranges) {
            this.ranges = List.copyOf(ranges);
            long count = 0;
            for (Range range : ranges)
                count = Math.addExact(count, Math.subtractExact(range.endExclusive, range.start));
            this.size = count;
        }

        static UserRanges parse(String configured) {
            if (CoreGuards.isBlank(configured)) return new UserRanges(List.of());
            List<Range> ranges = new ArrayList<>();
            for (String value : configured.split(",", -1)) {
                String[] fields = value.trim().split(":", -1);
                CoreGuards.rejectIf(fields.length != 2, () -> "invalid user range: " + value);
                long start;
                long end;
                try {
                    start = Long.parseLong(fields[0]);
                    end = Long.parseLong(fields[1]);
                } catch (NumberFormatException exception) {
                    throw new IllegalArgumentException("invalid user range: " + value, exception);
                }
                CoreGuards.rejectIf(
                        start <= 0 || end <= start, () -> "invalid user range: " + value);
                ranges.add(new Range(start, end));
            }
            ranges.sort((left, right) -> Long.compare(left.start, right.start));
            for (int index = 1; index < ranges.size(); index++) {
                CoreGuards.rejectIf(
                        ranges.get(index).start < ranges.get(index - 1).endExclusive,
                        "overlapping user ranges");
            }
            return new UserRanges(ranges);
        }

        long size() {
            return size;
        }

        Stream<Long> stream() {
            return StreamSupport.stream(spliterator(), false);
        }

        boolean overlaps(UserRanges other) {
            int left = 0;
            int right = 0;
            while (left < ranges.size() && right < other.ranges.size()) {
                Range a = ranges.get(left);
                Range b = other.ranges.get(right);
                if (a.start < b.endExclusive && b.start < a.endExclusive) return true;
                if (a.endExclusive <= b.start) left++;
                else right++;
            }
            return false;
        }

        boolean contains(long userId) {
            int low = 0;
            int high = ranges.size() - 1;
            while (low <= high) {
                int middle = (low + high) >>> 1;
                Range range = ranges.get(middle);
                if (userId < range.start) {
                    high = middle - 1;
                } else if (userId >= range.endExclusive) {
                    low = middle + 1;
                } else return true;
            }
            return false;
        }

        String canonical() {
            return ranges.stream()
                    .map(range -> range.start + ":" + range.endExclusive)
                    .reduce((left, right) -> left + ',' + right)
                    .orElse("");
        }

        @Override
        public Iterator<Long> iterator() {
            return iterator(0);
        }

        Iterator<Long> iterator(long skip) {
            CoreGuards.rejectIf(skip < 0 || skip > size, () -> "invalid range offset " + skip);
            return new Iterator<>() {
                private int rangeIndex;
                private long current = ranges.isEmpty() ? 0 : ranges.getFirst().start;
                private long remainingSkip = skip;

                {
                    while (rangeIndex < ranges.size() && remainingSkip > 0) {
                        Range range = ranges.get(rangeIndex);
                        long available = Math.subtractExact(range.endExclusive, current);
                        if (remainingSkip < available) {
                            current = Math.addExact(current, remainingSkip);
                            remainingSkip = 0;
                        } else {
                            remainingSkip -= available;
                            rangeIndex++;
                            if (rangeIndex < ranges.size()) current = ranges.get(rangeIndex).start;
                        }
                    }
                }

                @Override
                public boolean hasNext() {
                    return rangeIndex < ranges.size();
                }

                @Override
                public Long next() {
                    if (!hasNext()) throw new NoSuchElementException();
                    long value = current;
                    Range range = ranges.get(rangeIndex);
                    current = Math.incrementExact(current);
                    if (current == range.endExclusive) {
                        rangeIndex++;
                        if (rangeIndex < ranges.size()) current = ranges.get(rangeIndex).start;
                    }
                    return value;
                }
            };
        }

        @Override
        public Spliterator<Long> spliterator() {
            return Spliterators.spliterator(
                    iterator(),
                    size,
                    Spliterator.ORDERED
                            | Spliterator.DISTINCT
                            | Spliterator.IMMUTABLE
                            | Spliterator.NONNULL);
        }

        private record Range(long start, long endExclusive) {}
    }

    private static final class Progress {
        private Phase phase = Phase.USERS;
        private long userIndex;
        private long makerIndex;
        private int liquidationPages;
        private long liquidationCursor;
        private boolean liquidationPurposeStarted;
        private boolean coreHashSeen;
        private long coreStateHash;
        private byte[] stateHash = EMPTY_HASH.clone();
        private final Map<String, Long> funds = new HashMap<>();
        private final Map<StateKey, Long> liquidation = new HashMap<>();

        static Progress load(Config config) {
            if (config.checkpoint == null || !Files.exists(config.checkpoint))
                return new Progress();
            Properties values = new Properties();
            try (var reader = Files.newBufferedReader(config.checkpoint, StandardCharsets.UTF_8)) {
                values.load(reader);
            } catch (IOException exception) {
                throw new IllegalStateException(
                        "failed to read reconciliation checkpoint", exception);
            }
            CoreGuards.rejectStateIf(
                    !config.fingerprint().equals(required(values, "fingerprint")),
                    "reconciliation checkpoint configuration changed");
            Progress progress = new Progress();
            progress.phase = Phase.valueOf(required(values, "phase"));
            progress.userIndex = positiveOrZero(values, "userIndex");
            progress.makerIndex = positiveOrZero(values, "makerIndex");
            progress.liquidationPages = Math.toIntExact(positiveOrZero(values, "liquidationPages"));
            progress.liquidationCursor = positiveOrZero(values, "liquidationCursor");
            progress.liquidationPurposeStarted =
                    Boolean.parseBoolean(required(values, "liquidationPurposeStarted"));
            progress.coreHashSeen = Boolean.parseBoolean(required(values, "coreHashSeen"));
            progress.coreStateHash = Long.parseLong(required(values, "coreStateHash"));
            progress.stateHash = unhex(required(values, "stateHash"));
            values.stringPropertyNames().stream()
                    .sorted()
                    .forEach(name -> {
                        if (name.startsWith("fund.")) {
                            progress.funds.put(
                                    name.substring(5), Long.parseLong(values.getProperty(name)));
                        } else if (name.startsWith("liquidation.")) {
                            progress.liquidation.put(
                                    StateKey.decode(name.substring(12)),
                                    Long.parseLong(values.getProperty(name)));
                        }
                    });
            return progress;
        }

        void save(Config config) {
            if (config.checkpoint == null) return;
            Properties values = new Properties();
            values.setProperty("fingerprint", config.fingerprint());
            values.setProperty("phase", phase.name());
            values.setProperty("userIndex", Long.toString(userIndex));
            values.setProperty("makerIndex", Long.toString(makerIndex));
            values.setProperty("liquidationPages", Integer.toString(liquidationPages));
            values.setProperty("liquidationCursor", Long.toString(liquidationCursor));
            values.setProperty(
                    "liquidationPurposeStarted", Boolean.toString(liquidationPurposeStarted));
            values.setProperty("coreHashSeen", Boolean.toString(coreHashSeen));
            values.setProperty("coreStateHash", Long.toString(coreStateHash));
            values.setProperty("stateHash", hex(stateHash));
            funds.forEach(
                    (asset, amount) -> values.setProperty("fund." + asset, Long.toString(amount)));
            liquidation.forEach((key, amount) ->
                    values.setProperty("liquidation." + key.encoded(), Long.toString(amount)));
            Path absolute = config.checkpoint.toAbsolutePath();
            Path parent = absolute.getParent();
            CoreGuards.rejectIf(parent == null, "checkpoint requires a parent path");
            Path temporary = parent.resolve(absolute.getFileName() + ".tmp");
            try {
                Files.createDirectories(parent);
                try (var writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                    values.store(writer, "bounded funds reconciliation checkpoint");
                }
                Files.move(
                        temporary,
                        absolute,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException exception) {
                throw new IllegalStateException(
                        "failed to persist reconciliation checkpoint", exception);
            }
        }

        Result result(Config config) {
            return new Result(
                    config.users.size(),
                    config.makers.size(),
                    liquidationPages,
                    coreStateHash,
                    hex(stateHash),
                    hashFunds(funds),
                    0,
                    config.ledger.assets);
        }

        private static String required(Properties values, String name) {
            String value = values.getProperty(name);
            CoreGuards.rejectIf(CoreGuards.isBlank(value), () -> "checkpoint missing " + name);
            return value;
        }

        private static long positiveOrZero(Properties values, String name) {
            long value = Long.parseLong(required(values, name));
            CoreGuards.rejectIf(value < 0, () -> "checkpoint " + name + " is negative");
            return value;
        }
    }
}
