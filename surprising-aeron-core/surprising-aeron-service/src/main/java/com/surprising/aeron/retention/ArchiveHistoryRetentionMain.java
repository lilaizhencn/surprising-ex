package com.surprising.aeron.retention;

import com.surprising.aeron.protocol.CoreGuards;
import io.aeron.archive.client.*;
import io.aeron.cluster.RecordingLog;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import lombok.extern.slf4j.Slf4j;

/** Purges command-log segments older than the retained history on one running node. */
@Slf4j
public final class ArchiveHistoryRetentionMain {
    private ArchiveHistoryRetentionMain() {}

    public static void main(String[] args) throws Exception {
        Path clusterDir = null;
        Path aeronDir = null;
        Path checkpoint = null;
        String controlChannel = "aeron:ipc?term-length=1m";
        Duration retention = Duration.ofDays(7);
        boolean allowLatestSnapshot = false;
        boolean takeSnapshot = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--cluster-dir" -> clusterDir = Path.of(required(args, ++i, arg));
                case "--aeron-dir" -> aeronDir = Path.of(required(args, ++i, arg));
                case "--checkpoint" -> checkpoint = Path.of(required(args, ++i, arg));
                case "--control-channel" -> controlChannel = required(args, ++i, arg);
                case "--retention-days" -> {
                    int days = Integer.parseInt(required(args, ++i, arg));
                    CoreGuards.rejectIf(days < 1, "retention days must be positive");
                    retention = Duration.ofDays(days);
                }
                case "--retention-hours" -> {
                    int hours = Integer.parseInt(required(args, ++i, arg));
                    CoreGuards.rejectIf(hours < 1, "retention hours must be positive");
                    retention = Duration.ofHours(hours);
                }
                case "--allow-latest-snapshot" -> allowLatestSnapshot = true;
                case "--take-snapshot" -> takeSnapshot = true;
                default -> throw new IllegalArgumentException("unknown argument " + arg);
            }
        }
        if (clusterDir == null || aeronDir == null || (checkpoint == null && !allowLatestSnapshot)) {
            throw new IllegalArgumentException(
                    "cluster dir, aeron dir and export checkpoint (or --allow-latest-snapshot) are"
                            + " required");
        }
        if (takeSnapshot) {
            boolean triggered = io.aeron.cluster.ClusterTool.snapshot(clusterDir.toFile(), System.out);
            log.info("RETENTION=SNAPSHOT triggered={}", triggered);
            if (triggered) {
                Thread.sleep(3000L);
            }
        }
        long exported;
        if (checkpoint != null) {
            if (!Files.isRegularFile(checkpoint)) {
                log.info("RETENTION=SKIPPED reason=export-checkpoint-missing");
                return;
            }
            exported = ArchiveHistoryRetention.readExportLogPosition(checkpoint);
        } else {
            exported = Long.MAX_VALUE;
        }
        List<ArchiveHistoryRetention.Snapshot> snapshots = new ArrayList<>();
        Set<Long> termRecordings = new LinkedHashSet<>();
        try (RecordingLog recordingLog = new RecordingLog(clusterDir.toFile(), false)) {
            for (RecordingLog.Entry entry : recordingLog.entries()) {
                if (entry.type == RecordingLog.ENTRY_TYPE_TERM && entry.isValid) {
                    termRecordings.add(entry.recordingId);
                } else if (entry.type == RecordingLog.ENTRY_TYPE_SNAPSHOT) {
                    snapshots.add(
                            new ArchiveHistoryRetention.Snapshot(
                                    entry.logPosition,
                                    entry.timestamp,
                                    entry.serviceId,
                                    entry.isValid));
                }
            }
        }
        long purgePosition =
                ArchiveHistoryRetention.commandLogPurgePosition(
                        snapshots, exported, System.currentTimeMillis(), retention);
        if (purgePosition < 0 || termRecordings.isEmpty()) {
            log.info("RETENTION=IDLE exported={} purgePosition={}", exported, purgePosition);
            return;
        }
        long deleted = 0;
        try (AeronArchive archive =
                AeronArchive.connect(
                        new AeronArchive.Context()
                                .aeronDirectoryName(aeronDir.toString())
                                .controlRequestChannel(controlChannel)
                                .controlResponseChannel(controlChannel))) {
            for (long recordingId : termRecordings)
                deleted += purge(archive, recordingId, purgePosition);
        }
        log.info("RETENTION=PURGED position={} segments={}", purgePosition, deleted);
    }

    private static long purge(AeronArchive archive, long recordingId, long purgePosition) {
        long[] start = {-1};
        int[] termLength = {0};
        int[] segmentLength = {0};
        if (archive.listRecording(
                                recordingId,
                                (_,
                                        _,
                                        _,
                                        _,
                                        _,
                                        startPosition,
                                        _,
                                        _,
                                        segmentFileLength,
                                        termBufferLength,
                                        _,
                                        _,
                                        _,
                                        _,
                                        _,
                                        _) -> {
                                    start[0] = startPosition;
                                    termLength[0] = termBufferLength;
                                    segmentLength[0] = segmentFileLength;
                                })
                        < 1
                || start[0] < 0) {
            return 0;
        }
        long aligned =
                AeronArchive.segmentFileBasePosition(
                        start[0], purgePosition, termLength[0], segmentLength[0]);
        if (aligned <= start[0]) return 0;
        try {
            return archive.purgeSegments(recordingId, aligned);
        } catch (ArchiveException busy) {
            log.warn(
                    "RETENTION=RECORDING_BUSY recordingId={} reason={}",
                    recordingId,
                    busy.getMessage());
            return 0;
        }
    }

    private static String required(String[] args, int index, String name) {
        if (index >= args.length || args[index].isBlank())
            throw new IllegalArgumentException(name + " requires a value");
        return args[index];
    }
}
