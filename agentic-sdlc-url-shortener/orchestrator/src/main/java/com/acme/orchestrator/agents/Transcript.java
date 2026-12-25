package com.acme.orchestrator.agents;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.support.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Everything one stage execution exchanged with its model, for a person reviewing why an agent did what it did:
 * the role prompt and brief it was given, each tool call with its arguments and result, the reasoning summaries
 * the provider returned, each reply and what it cost. Appended to
 * {@code runs/<id>/transcripts/<stage>-<execution>.jsonl}, one JSON object per line.
 *
 * <p>Unlike the activity feed (one short line per step), this keeps the content, so long texts (a file read, a
 * whole prompt) are cut at {@link #MAX_TEXT} characters. Like the feed it is best effort and never affects the
 * run; the hash-chained audit log stays the record of decisions. It holds what the model saw, which is the
 * workspace's code: it lives in the run directory and is served only to people who can open the run.
 */
public final class Transcript {

    private static final Logger log = LoggerFactory.getLogger(Transcript.class);
    public static final int MAX_TEXT = 20_000;

    /** A transcript that records nothing (tests, and agents run outside a coordinator). */
    public static final Transcript NONE = new Transcript(null);

    private final Path file;

    private Transcript(Path file) {
        this.file = file;
    }

    public static Transcript at(Path file) {
        return new Transcript(file);
    }

    /** Where a stage execution's transcript lives, under the run's directory. */
    public static Path file(Path transcriptsDir, String stage, int execution) {
        return transcriptsDir.resolve(stage + "-" + execution + ".jsonl");
    }

    /**
     * One entry. {@code kind}: request, thinking, turn, tool_call, tool_result, reply, done, error. String values
     * longer than {@link #MAX_TEXT} are cut, with the original length noted.
     */
    public synchronized void record(String kind, Map<String, ?> fields) {
        if (file == null) {
            return;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ts", Instant.now().toString());
        entry.put("kind", kind);
        fields.forEach((k, v) -> entry.put(k, v instanceof String s ? cut(s) : v));
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, Json.COMPACT.writeValueAsString(entry) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            log.debug("transcript not recorded: {}", e.getMessage());
        }
    }

    static String cut(String s) {
        return s.length() <= MAX_TEXT ? s : s.substring(0, MAX_TEXT) + "\n... [cut: " + s.length() + " characters in all]";
    }

    /** Every entry of a transcript, oldest first; empty if there is none. A line still being written is skipped. */
    public static List<JsonNode> read(Path file) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<JsonNode> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                try {
                    out.add(Json.MAPPER.readTree(line));
                } catch (RuntimeException e) {
                    // a line still being written
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        return out;
    }
}
