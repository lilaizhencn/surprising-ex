package com.surprising.aeron.tools.replay;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.product.api.ProductLine;
import java.nio.file.*;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class SnapshotInspectMain {
    private SnapshotInspectMain() {}

    public static void main(String[] args) throws Exception {
        CoreGuards.rejectIf(
                args.length != 2, "usage: SnapshotInspectMain <PRODUCT_LINE> <snapshot-file>");
        ProductLine productLine = ProductLine.requireExternalCode(args[0]);
        var manifest =
                TradingCore.inspectSnapshot(productLine, Files.readAllBytes(Path.of(args[1])));
        log.info(
                "{}",
                String.format(
                                java.util.Locale.ROOT,
                                "productLine=%s schemaVersion=%d snapshotId=%d"
                                        + " appliedCommandCount=%d businessStateHash=%016x"
                                        + " checksum=%016x%n",
                                manifest.productLine(),
                                manifest.schemaVersion(),
                                manifest.snapshotId(),
                                manifest.appliedCommandCount(),
                                manifest.businessStateHash(),
                                manifest.checksum())
                        .stripTrailing());
    }
}
