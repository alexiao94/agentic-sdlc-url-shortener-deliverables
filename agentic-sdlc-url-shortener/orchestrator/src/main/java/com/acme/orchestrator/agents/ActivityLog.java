package com.acme.orchestrator.agents;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.support.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What an agent is doing right now, for people watching the run: one line per step (a model call, a file
 * read or written, a test run), appended to {@code runs/<id>/activity/<stage>-<execution>.jsonl}.
 *
 * <p>Not the audit log: the audit log is the hash-chained record of decisions and outcomes; this is a
 * progress feed, best effort, and losing a line never affects the run. Texts are short summaries, never
 * file contents or prompts.
 */
public final class ActivityLog {

    private static final Logger log = LoggerFactory.getLogger(ActivityLog.class);
    public static final int MAX_TEXT = 400;

    /** One step. {@code kind}: start, model, read, search, write, delete, tests, blocked, error, done, note. */
    public record Entry(String ts, String kind, String text) {
    }

    /** A log that records nothing (tests, and agents run outside a coordinator). */
    public static final ActivityLog NONE = new ActivityLog(null);

    private final Path file;

    private ActivityLog(Path file) {
        this.file = file;
    }

    public static ActivityLog at(Path file) {
        return new ActivityLog(file);
    }

    /** Where a stage execution's feed lives, under the run's directory. */
    public static Path file(Path activityDir, String stage, int execution) {
        return activityDir.resolve(stage + "-" + execution + ".jsonl");
    }

    /**
     * The same stage execution's full transcript: {@code runs/<id>/transcripts/<stage>-<execution>.jsonl}, next
     * to this feed's {@code activity/} folder. {@link Transcript#NONE} when this log records nothing.
     */
    public Transcript transcript() {
        if (file == null || file.getParent() == null || file.getParent().getParent() == null) {
            return Transcript.NONE;
        }
        return Transcript.at(file.getParent().getParent().resolve("transcripts").resolve(file.getFileName()));
    }

    public synchronized void note(String kind, String text) {
        if (file == null) {
            return;
        }
        String one = text == null ? "" : text.replace("\r", "").strip();
        if (one.length() > MAX_TEXT) {
            one = one.substring(0, MAX_TEXT - 3) + "...";
        }
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, Json.COMPACT.writeValueAsString(new Entry(Instant.now().toString(), kind, one)) + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            log.debug("activity not recorded: {}", e.getMessage());
        }
    }

    /** The last {@code limit} entries of a feed; empty if there is none. Lines being written are skipped. */
    public static List<Entry> read(Path file, int limit) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }
        List<Entry> out = new ArrayList<>();
        for (String line : lines.subList(Math.max(0, lines.size() - limit), lines.size())) {
            try {
                var n = Json.MAPPER.readTree(line);
                out.add(new Entry(n.path("ts").asString(""), n.path("kind").asString(""), n.path("text").asString("")));
            } catch (RuntimeException e) {
                // a line still being written
            }
        }
        return out;
    }

    /** For the web console: entries as plain maps. */
    public static List<Map<String, String>> asMaps(List<Entry> entries) {
        return entries.stream().map(e -> Map.of("ts", e.ts(), "kind", e.kind(), "text", e.text())).toList();
    }
}
