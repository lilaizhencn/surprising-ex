package com.surprising.aeron.config;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.export.CoreProjectionExportConfiguration;
import io.aeron.driver.ThreadingMode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** 轻量级纯 Java 配置加载器：按 application.yml → profile yml → 外部配置文件 → CLI 参数 → JVM 系统属性顺序合并，零 Spring 依赖。 */
public final class CoreConfigLoader {
    private final Map<String, String> values;

    private CoreConfigLoader(Map<String, String> values) {
        this.values = values;
    }

    public static CoreConfigLoader load(String[] args) {
        Map<String, String> map = new LinkedHashMap<>();
        loadClasspathYaml(map, "application.yml");
        Map<String, String> cli = parseCliArgs(args);
        Map<String, String> sys = readSystemProperties();
        String activeProfiles =
                firstNonBlank(
                        sys.get("spring.profiles.active"),
                        cli.get("spring.profiles.active"),
                        map.get("spring.profiles.active"));
        if (activeProfiles != null) {
            for (String profile : activeProfiles.split(",")) {
                String trimmed = profile.trim();
                if (!trimmed.isEmpty()) loadClasspathYaml(map, "application-" + trimmed + ".yml");
            }
        }
        String locations =
                firstNonBlank(
                        sys.get("spring.config.location"),
                        cli.get("spring.config.location"),
                        sys.get("spring.config.additional-location"),
                        cli.get("spring.config.additional-location"));
        if (locations != null) {
            for (String loc : locations.split(",")) {
                String cleaned =
                        loc.trim().replaceFirst("^optional:", "").replaceFirst("^file:", "");
                if (cleaned.isEmpty()) continue;
                Path path = Path.of(cleaned);
                if (Files.isRegularFile(path)) loadFileYaml(map, path);
            }
        }
        map.putAll(cli);
        map.putAll(sys);
        return new CoreConfigLoader(map);
    }

    public static CoreConfigLoader fromProperties(Map<String, String> overrides) {
        Map<String, String> map = new LinkedHashMap<>();
        loadClasspathYaml(map, "application.yml");
        if (overrides != null) {
            for (var entry : overrides.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    map.put(normalizeKey(entry.getKey()), entry.getValue());
                }
            }
        }
        return new CoreConfigLoader(map);
    }

    public static CoreConfigLoader fromYaml(String yamlContent) {
        Map<String, String> map = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(new java.io.StringReader(yamlContent))) {
            parseSimpleYaml(map, reader);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
        return new CoreConfigLoader(map);
    }

    public static CoreConfigLoader fromSystemProperties() {
        Map<String, String> map = new LinkedHashMap<>();
        map.putAll(readSystemProperties());
        return new CoreConfigLoader(map);
    }

    public CoreConfiguration coreConfiguration() {
        CoreConfiguration cfg = new CoreConfiguration();
        cfg.setMatchingEngines(
                getInt("surprising.aeron.matching-engines", cfg.getMatchingEngines()));
        cfg.setAccountLanes(getInt("surprising.aeron.account-lanes", cfg.getAccountLanes()));
        cfg.setAccountLaneSeed(
                getLong("surprising.aeron.account-lane-seed", cfg.getAccountLaneSeed()));
        cfg.setMatcherWindowSize(
                getInt("surprising.aeron.matcher-window-size", cfg.getMatcherWindowSize()));
        cfg.setMatchingCompletionCapacity(
                getInt(
                        "surprising.aeron.matching-completion-capacity",
                        cfg.getMatchingCompletionCapacity()));
        cfg.setAccountLaneQueueCapacity(
                getInt(
                        "surprising.aeron.account-lane-queue-capacity",
                        cfg.getAccountLaneQueueCapacity()));
        cfg.getCpuAffinity()
                .setEnabled(
                        getBoolean(
                                "surprising.aeron.cpu-affinity.enabled",
                                cfg.getCpuAffinity().isEnabled()));
        cfg.getCpuAffinity()
                .setOwnerCpu(
                        getInt(
                                "surprising.aeron.cpu-affinity.owner-cpu",
                                cfg.getCpuAffinity().getOwnerCpu()));
        cfg.getCpuAffinity()
                .setMatcherCpu(
                        getInt(
                                "surprising.aeron.cpu-affinity.matcher-cpu",
                                cfg.getCpuAffinity().getMatcherCpu()));
        cfg.getCpuAffinity()
                .setLane0Cpu(
                        getInt(
                                "surprising.aeron.cpu-affinity.lane0-cpu",
                                cfg.getCpuAffinity().getLane0Cpu()));
        cfg.getCpuAffinity()
                .setLane1Cpu(
                        getInt(
                                "surprising.aeron.cpu-affinity.lane1-cpu",
                                cfg.getCpuAffinity().getLane1Cpu()));
        String productLine = getString("surprising.aeron.product-line", null);
        if (productLine != null) cfg.setProductLine(productLine);
        cfg.setNodeId(getInt("surprising.aeron.node-id", cfg.getNodeId()));
        String hostnames = getString("surprising.aeron.hostnames", null);
        if (hostnames != null) cfg.setHostnames(hostnames);
        String dataDir = getString("surprising.aeron.data-dir", null);
        if (dataDir != null && !dataDir.isBlank()) cfg.setDataDir(Path.of(dataDir.trim()));
        return cfg;
    }

    public CoreRuntimeConfiguration runtimeConfiguration() {
        int laneCompletionSpins = getInt("surprising.aeron.lane-completion-spins", 1024);
        int maxPendingMatching = getInt("surprising.aeron.max-pending-matching", 4096);
        int snapshotTimeoutSeconds = getInt("surprising.aeron.snapshot-timeout-seconds", 300);
        int ownerInputBatchSize = getInt("surprising.aeron.owner-input-batch-size", 64);
        int ownerCommandWindow = getInt("surprising.aeron.owner-command-window", 256);
        int decoderCacheSlots = getInt("surprising.aeron.decoder-cache-slots", 4096);
        int matcherGroupSize = getInt("surprising.aeron.matcher-group-size", 256);
        int matcherGroupNanos = getInt("surprising.aeron.matcher-group-nanos", 10000);
        int laneInitialEntities = getInt("surprising.aeron.lane-initial-entities", 1024);
        int snapshotMaxBytes = getInt("surprising.aeron.snapshot.max-bytes", 1_073_741_824);
        Set<Long> selfTradeUsers =
                parseLongSet(getString("surprising.aeron.self-trade-allowed-users", null));
        return new CoreRuntimeConfiguration(
                laneCompletionSpins,
                maxPendingMatching,
                snapshotTimeoutSeconds,
                ownerInputBatchSize,
                ownerCommandWindow,
                decoderCacheSlots,
                matcherGroupSize,
                matcherGroupNanos,
                laneInitialEntities,
                new CoreRuntimeConfiguration.SnapshotLimits(snapshotMaxBytes),
                selfTradeUsers);
    }

    public CoreTransportConfiguration transportConfiguration() {
        int maxSessions = getInt("surprising.aeron.max-concurrent-sessions", 64);
        String threadingRaw = getString("surprising.aeron.core.threading-mode", "");
        ThreadingMode threadingMode =
                CoreGuards.isBlank(threadingRaw)
                        ? null
                        : ThreadingMode.valueOf(threadingRaw.trim().toUpperCase(Locale.ROOT));
        String idleRaw = getString("surprising.aeron.service.idle-strategy", "");
        CoreTransportConfiguration.ServiceIdleStrategy idleStrategy =
                CoreGuards.isBlank(idleRaw)
                        ? null
                        : CoreTransportConfiguration.ServiceIdleStrategy.valueOf(
                                idleRaw.trim().toUpperCase(Locale.ROOT));
        String ingressChannel =
                getString("surprising.aeron.cluster-ingress-channel", "aeron:udp?term-length=16m");
        String archiveLocalControl =
                getString(
                        "surprising.aeron.archive-local-control-channel",
                        "aeron:ipc?term-length=1m");
        return new CoreTransportConfiguration(
                maxSessions,
                new CoreTransportConfiguration.Driver(threadingMode),
                new CoreTransportConfiguration.Service(idleStrategy),
                ingressChannel,
                archiveLocalControl);
    }

    public RealtimeConfiguration realtimeConfiguration() {
        String channel = getString("surprising.realtime.channel", "");
        String directory = getString("surprising.realtime.directory", null);
        int stream = getInt("surprising.realtime.stream", 2101);
        String controlChannel = getString("surprising.realtime.control-channel", "");
        int controlStream = getInt("surprising.realtime.control-stream", 2102);
        return new RealtimeConfiguration(channel, directory, stream, controlChannel, controlStream);
    }

    public CoreProjectionExportConfiguration exportConfiguration() {
        CoreProjectionExportConfiguration cfg = new CoreProjectionExportConfiguration();
        cfg.setEnabled(getBoolean("surprising.aeron.export.enabled", cfg.isEnabled()));
        cfg.setBootstrapServers(
                getString("surprising.aeron.export.bootstrap-servers", cfg.getBootstrapServers()));
        cfg.setQueueCapacity(
                getInt("surprising.aeron.export.queue-capacity", cfg.getQueueCapacity()));
        cfg.setBatchMaxDelayMillis(
                getLong(
                        "surprising.aeron.export.batch-max-delay-millis",
                        cfg.getBatchMaxDelayMillis()));
        cfg.setBatchMaxRecords(
                getInt("surprising.aeron.export.batch-max-records", cfg.getBatchMaxRecords()));
        cfg.setActivityIntervalMillis(
                getLong(
                        "surprising.aeron.export.activity-interval-millis",
                        cfg.getActivityIntervalMillis()));
        return cfg;
    }

    public String getString(String key, String fallback) {
        String v = values.get(normalizeKey(key));
        return v == null ? fallback : v;
    }

    public int getInt(String key, int fallback) {
        String v = getString(key, null);
        return CoreGuards.isBlank(v) ? fallback : Integer.parseInt(v.trim());
    }

    public long getLong(String key, long fallback) {
        String v = getString(key, null);
        return CoreGuards.isBlank(v) ? fallback : Long.parseLong(v.trim());
    }

    public boolean getBoolean(String key, boolean fallback) {
        String v = getString(key, null);
        return CoreGuards.isBlank(v) ? fallback : Boolean.parseBoolean(v.trim());
    }

    private static Set<Long> parseLongSet(String raw) {
        if (CoreGuards.isBlank(raw)) return Set.of();
        Set<Long> set = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String t = part.trim();
            if (!t.isEmpty()) set.add(Long.parseLong(t));
        }
        return Set.copyOf(set);
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) return c.trim();
        }
        return null;
    }

    private static Map<String, String> parseCliArgs(String[] args) {
        Map<String, String> cli = new LinkedHashMap<>();
        if (args == null) return cli;
        for (String arg : args) {
            if (arg == null || !arg.startsWith("--")) continue;
            int eq = arg.indexOf('=');
            if (eq > 2) {
                cli.put(normalizeKey(arg.substring(2, eq)), arg.substring(eq + 1));
            }
        }
        return cli;
    }

    private static Map<String, String> readSystemProperties() {
        Map<String, String> sys = new LinkedHashMap<>();
        for (String name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith("surprising.")
                    || name.startsWith("spring.")
                    || name.equals("aeron.dir")) {
                String value = System.getProperty(name);
                if (value != null) sys.put(normalizeKey(name), value);
            }
        }
        return sys;
    }

    private static void loadClasspathYaml(Map<String, String> target, String resource) {
        try (InputStream in =
                CoreConfigLoader.class.getClassLoader().getResourceAsStream(resource)) {
            if (in != null)
                parseSimpleYaml(
                        target,
                        new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)));
        } catch (IOException ignored) {
            // Optional resource
        }
    }

    private static void loadFileYaml(Map<String, String> target, Path file) {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            parseSimpleYaml(target, reader);
        } catch (IOException failure) {
            throw new IllegalStateException("Failed to read configuration file: " + file, failure);
        }
    }

    static void parseSimpleYaml(Map<String, String> target, BufferedReader reader)
            throws IOException {
        Deque<int[]> indents = new ArrayDeque<>();
        Deque<String> prefixes = new ArrayDeque<>();
        String line;
        while ((line = reader.readLine()) != null) {
            String stripped = stripComment(line);
            if (stripped.isBlank()) continue;
            int indent = 0;
            while (indent < stripped.length() && stripped.charAt(indent) == ' ') indent++;
            String content = stripped.substring(indent);
            int colon = content.indexOf(':');
            if (colon <= 0) continue;
            String key = content.substring(0, colon).trim();
            String val = content.substring(colon + 1).trim();
            while (!indents.isEmpty() && indents.peek()[0] >= indent) {
                indents.pop();
                prefixes.pop();
            }
            String fullKey = prefixes.isEmpty() ? key : prefixes.peek() + "." + key;
            if (val.isEmpty()) {
                indents.push(new int[] {indent});
                prefixes.push(fullKey);
            } else {
                target.put(normalizeKey(fullKey), unquote(val));
            }
        }
    }

    private static String stripComment(String line) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            else if (c == '"' && !inSingle) inDouble = !inDouble;
            else if (c == '#'
                    && !inSingle
                    && !inDouble
                    && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static String unquote(String val) {
        if (val.length() >= 2
                && ((val.startsWith("\"") && val.endsWith("\""))
                        || (val.startsWith("'") && val.endsWith("'")))) {
            return val.substring(1, val.length() - 1);
        }
        return val;
    }

    public static String normalizeKey(String key) {
        StringBuilder out = new StringBuilder(key.length() + 4);
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '_') {
                out.append('-');
            } else if (Character.isUpperCase(c)) {
                if (i > 0
                        && out.charAt(out.length() - 1) != '.'
                        && out.charAt(out.length() - 1) != '-') out.append('-');
                out.append(Character.toLowerCase(c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
