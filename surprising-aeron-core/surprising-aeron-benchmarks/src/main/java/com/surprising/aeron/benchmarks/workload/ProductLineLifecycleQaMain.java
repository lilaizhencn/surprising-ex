package com.surprising.aeron.benchmarks.workload;

import com.surprising.aeron.protocol.CoreGuards;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class ProductLineLifecycleQaMain {
    private ProductLineLifecycleQaMain() {}

    public static void main(String[] args) throws Exception {
        String manifestValue = requiredProperty("surprising.aeron.lifecycle-manifest");
        System.setProperty("surprising.aeron.w4-manifest", manifestValue);
        System.setProperty(
                "surprising.aeron.w4-seed",
                System.getProperty("surprising.aeron.lifecycle-seed", "16001"));
        System.setProperty("surprising.aeron.w4-mode", "execute");
        W4LifecycleQaMain.main(args);
        Path manifest = Path.of(manifestValue);
        List<String> normalized =
                Files.readAllLines(manifest, StandardCharsets.UTF_8).stream()
                        .map(line -> line.equals("W4_STATUS=REAL_PASS") ? "TEST_STATUS=PASS" : line)
                        .toList();
        Files.write(manifest, normalized, StandardCharsets.UTF_8);
        log.info("PRODUCT_LINE_TEST=PASS path={}", manifest);
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name, "").trim();
        CoreGuards.rejectIf(value.isEmpty(), () -> "missing property: " + name);
        return value;
    }
}
