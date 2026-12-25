// SPDX-FileCopyrightText: 2026 LiQiyeDev
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package com.botmaker.runlog;

import com.botmaker.runlog.api.Level;
import com.botmaker.runlog.api.LogLine;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * One run's log on disk: {@code target/botmaker-runs/<yyyyMMdd-HHmmss>/run.jsonl} in the bot's folder, JSON Lines,
 * the {@linkplain RunFacts run's facts} first, headed by the {@linkplain RunLogs#FORMAT format} and
 * {@linkplain RunLogs#WRITER writer}, then one trace line per line, each flushed as written so a run that dies keeps
 * every whole line before it ({@link RunLogs} skips a torn last one). Written by the bot's own process from
 * shared's {@code Diag} file sink, so it works under Studio, a run copy and the dashboard alike (spec
 * {@code docs/superpowers/specs/2026-11-03-run-reports-design.md} §2).
 *
 * <p><b>Bounded.</b> The last {@value #KEEP_RUNS} runs' folders are kept, the folder the miss frames share
 * ({@link #newFolder}); so are an older one that wrote in the last hour, since it may still be running, and the newest
 * {@value #KEEP_UNSENT} older ones that hold {@linkplain #UNSENT_REPORTS reports not sent}.
 * A log stops taking debug lines past {@value #DEBUG_BYTES} bytes and every line past {@value #MAX_BYTES}, saying so
 * once: new lines are dropped, old ones never rewritten.
 */
public final class RunLog implements AutoCloseable {

    /** Where runs' folders go, relative to the bot's folder. */
    public static final Path FOLDER = Path.of("target", "botmaker-runs");
    /** The log's file name in its run's folder. */
    public static final String FILE = "run.jsonl";
    public static final int KEEP_RUNS = 5;
    /** The file a run's folder keeps the reports not sent yet in: shared's {@code IssueSender.PENDING}. */
    public static final String UNSENT_REPORTS = "reports-pending.json";
    /** The most old runs kept for the reports they have not sent. */
    static final int KEEP_UNSENT = 20;
    /** A run that wrote this lately may still be running. */
    private static final Duration MAY_RUN = Duration.ofHours(1);
    static final long MAX_BYTES = 5L * 1024 * 1024;
    static final long DEBUG_BYTES = 4L * 1024 * 1024;

    private static final DateTimeFormatter RUN_NAME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final Path folder;
    private final OutputStream out;
    private long bytes;
    private boolean full;
    private boolean closed;

    private RunLog(Path folder, OutputStream out) {
        this.folder = folder;
        this.out = out;
    }

    /** Starts a run's log in a new folder under {@code root}, its facts as the first line. */
    public static RunLog start(Path root, RunFacts facts, Clock clock) throws IOException {
        return in(newFolder(root, clock), facts);
    }

    /**
     * Starts a run's log in {@code folder}, a run's folder {@link #newFolder} made: the one the run's miss frames
     * already use, so a run has one folder.
     */
    public static RunLog in(Path folder, RunFacts facts) throws IOException {
        Files.createDirectories(folder);
        RunLog log = new RunLog(folder, Files.newOutputStream(folder.resolve(FILE)));
        ObjectNode first = Format1.MAPPER.createObjectNode();
        first.put("format", RunLogs.FORMAT);
        first.put("writer", RunLogs.WRITER);
        first.set("facts", Format1.MAPPER.valueToTree(facts));
        log.append(first.toString());
        return log;
    }

    /**
     * A new run's folder under {@code root}, named by {@code clock}'s local time and no other run's, after dropping
     * the earlier ones past the newest {@code KEEP_RUNS - 1} (but see <i>Bounded</i> above). The run log and the miss
     * frames share it.
     */
    public static Path newFolder(Path root, Clock clock) throws IOException {
        Files.createDirectories(root);
        prune(root, clock.instant().minus(MAY_RUN));
        String name = LocalDateTime.now(clock).format(RUN_NAME);
        for (int n = 1; ; n++) {
            try {
                return Files.createDirectory(root.resolve(n == 1 ? name : name + "-" + n));
            } catch (FileAlreadyExistsException taken) {
                // another run of this second has it: the next name
            }
        }
    }

    /** Drops {@code root}'s old runs, but those changed since {@code running}; one it cannot drop stays for a later run. */
    private static void prune(Path root, Instant running) {
        List<Path> old;
        try (Stream<Path> dirs = Files.list(root)) {
            old = dirs.filter(Files::isDirectory).sorted(Comparator.comparing(Path::getFileName).reversed())
                    .skip(KEEP_RUNS - 1).toList();
        } catch (IOException | UncheckedIOException unreadable) {
            return; // nothing is dropped this time
        }
        int unsent = 0;
        for (Path dir : old) {
            try {
                if (changed(dir).isAfter(running)) continue;
                if (Files.exists(dir.resolve(UNSENT_REPORTS)) && unsent++ < KEEP_UNSENT) continue;
                delete(dir);
            } catch (IOException | UncheckedIOException inUseOrGone) {
                // another run starting now may be dropping it too: the next start tries again
            }
        }
    }

    /** When a run last wrote: its log, or its folder, which is new before it has a log and changes with each frame. */
    private static Instant changed(Path dir) throws IOException {
        Instant folder = Files.getLastModifiedTime(dir).toInstant();
        Path log = dir.resolve(FILE);
        if (!Files.exists(log)) return folder;
        Instant written = Files.getLastModifiedTime(log).toInstant();
        return written.isAfter(folder) ? written : folder;
    }

    /** This run's folder. */
    public Path folder() {
        return folder;
    }

    /** This run's log file. */
    public Path file() {
        return folder.resolve(FILE);
    }

    /** Appends {@code line}, unless the log is past its cap for that level. Never throws: a lost line costs itself. */
    public synchronized void write(LogLine line) {
        if (closed || full) return;
        if (bytes >= MAX_BYTES) {
            full = true;
            // INFO, not a problem: a long run is not something to report.
            append(Format1.json(new LogLine(line.atMillis(), Level.INFO, "RunLog",
                    "The run's log is full; later lines are not kept.", 1, null, "", "", "", -1)));
            return;
        }
        if (bytes >= DEBUG_BYTES && line.level() == Level.DEBUG) return;
        append(Format1.json(line));
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            out.close();
        } catch (IOException ignored) {
            // the lines written are in the file already
        }
    }

    private void append(String json) {
        // Half of a character becomes a '?' here, where a Writer would refuse it and every line after it.
        byte[] line = (json + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            out.write(line);
            bytes += line.length;
        } catch (IOException ignored) {
            // a disk that refuses a line loses that line, never the run
        }
    }

    /** Deletes {@code dir} and everything under it, deepest first. */
    private static void delete(Path dir) throws IOException {
        try (Stream<Path> all = Files.walk(dir)) {
            for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
