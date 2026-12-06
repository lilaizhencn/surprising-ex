package com.surprising.aeron.tools.reconciliation;

import com.surprising.aeron.client.SurprisingAeronClient;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.CommandSource;
import com.surprising.product.api.ProductLine;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class ClusterFundsReconcileMain {
    private ClusterFundsReconcileMain() {}

    public static void main(String[] args) {
        ProductLine productLine = ProductLine.requireExternalCode(required("PRODUCT_LINE"));
        CoreGuards.rejectIf(
                productLine != ProductLine.LINEAR_PERPETUAL,
                "funds reconciliation requires LINEAR_PERPETUAL");
        var users = FundsReconciliation.UserRanges.parse(required("RECONCILE_USER_RANGES"));
        var makers = FundsReconciliation.UserRanges.parse(value("RECONCILE_MAKER_RANGES", ""));
        var ledger = FundsReconciliation.Ledger.read(Path.of(required("RECONCILE_LEDGER")));
        int pageSize = positiveInt("RECONCILE_LIQUIDATION_PAGE_SIZE", 100, 1_000);
        int maxPages = positiveInt("RECONCILE_MAX_LIQUIDATION_PAGES", 100_000, Integer.MAX_VALUE);
        String checkpointValue = value("RECONCILE_CHECKPOINT", "");
        Path checkpoint = checkpointValue.isEmpty() ? null : Path.of(checkpointValue);
        var config =
                new FundsReconciliation.Config(
                        productLine, users, makers, ledger, pageSize, maxPages, checkpoint);
        List<String> hosts =
                Arrays.stream(value("AERON_HOSTNAMES", "localhost,localhost,localhost").split(","))
                        .map(String::trim)
                        .filter(host -> !host.isEmpty())
                        .toList();
        CoreGuards.rejectIf(hosts.isEmpty(), "AERON_HOSTNAMES must contain a host");
        FundsReconciliation.Result result;
        try (var client =
                SurprisingAeronClient.connect(
                        productLine,
                        hosts,
                        value("AERON_EGRESS_HOSTNAME", "localhost"),
                        Duration.ofSeconds(10))) {
            result =
                    FundsReconciliation.reconcile(
                            config,
                            (type, userId, payload) ->
                                    query(client, productLine, type, userId, payload));
        }
        log.info(
                "fundsReconcile=PASS productLine={} users={} makers={} treasury=1"
                    + " liquidationPages={} fundsDiff={} coreStateHash={} stateHash={} fundsHash={}"
                    + " assets={}",
                productLine,
                result.userCount(),
                result.makerCount(),
                result.liquidationPages(),
                result.fundsDifference(),
                result.coreStateHash(),
                result.stateHash(),
                result.fundsHash(),
                result.assets());
    }

    private static com.surprising.aeron.protocol.CoreResponse query(
            SurprisingAeronClient client,
            ProductLine productLine,
            CoreMessageType type,
            long userId,
            byte[] payload) {
        long correlation = System.nanoTime();
        CoreMessage message =
                new CoreMessage(
                        CoreMessageHeader.query(
                                type,
                                UUID.randomUUID(),
                                productLine,
                                CommandSource.OPERATIONS,
                                0x46554E4453524543L,
                                correlation,
                                userId,
                                correlation,
                                correlation),
                        payload);
        return client.submit(message);
    }

    private static int positiveInt(String name, int defaultValue, int maximum) {
        String configured = value(name, Integer.toString(defaultValue));
        int parsed;
        try {
            parsed = Integer.parseInt(configured);
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(name + " must be an integer", exception);
        }
        CoreGuards.rejectIf(
                parsed < 1 || parsed > maximum, () -> name + " must be between 1 and " + maximum);
        return parsed;
    }

    private static String required(String name) {
        String configured = System.getenv(name);
        CoreGuards.rejectIf(CoreGuards.isBlank(configured), () -> name + " is required");
        return configured.trim();
    }

    private static String value(String name, String defaultValue) {
        String configured = System.getenv(name);
        return CoreGuards.isBlank(configured) ? defaultValue : configured.trim();
    }
}
