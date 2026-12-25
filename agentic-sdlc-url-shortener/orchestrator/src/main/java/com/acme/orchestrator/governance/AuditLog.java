package com.acme.orchestrator.governance;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.support.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Append-only, hash-chained audit trail (JSON Lines). Each event carries the
 * hash of the previous event, so deleting, reordering or editing any line is
 * detected by {@link #verify}. Every agent action, gate result, policy
 * finding, human decision and state transition is recorded here.
 */
public final class AuditLog {

    public static final String GENESIS = "0".repeat(64);

    /** One guard per log file in this process: writers in different threads or objects take turns. */
    private static final Map<Path, Object> GUARDS = new java.util.concurrent.ConcurrentHashMap<>();

    private final Path file;
    private final Path lockFile;
    private final Object guard;
    private String lastHash;
    private long sequence;
    /** Size of the file after this writer's last append; a different size means someone else appended. */
    private long knownSize;

    public AuditLog(Path file) {
        this.file = file;
        this.lockFile = file.resolveSibling(file.getFileName() + ".lock");
        this.guard = GUARDS.computeIfAbsent(file.toAbsolutePath().normalize(), k -> new Object());
        this.knownSize = -1;   // read the chain's end on the first append
    }

    /**
     * Appends an event to the chain. Several writers may share a log (the running coordinator, and a person
     * stopping or recovering the run from the web console or another terminal), so each append takes the
     * chain's current end from the file itself, under a lock: in this process by a guard per file, across
     * processes by an exclusive lock on a sibling {@code .lock} file (not on the log, which readers keep
     * reading meanwhile).
     *
     * @param actor  who acted: {@code agent:<name>}, {@code human:<name>}, {@code system}, {@code policy}
     * @param action what happened, e.g. {@code stage.started}, {@code gate.failed}, {@code approval.granted}
     */
    public JsonNode record(String runId, String stage, String actor, String action, Map<String, ?> details) {
        synchronized (guard) {
            try {
                Files.createDirectories(file.getParent());
                try (java.nio.channels.FileChannel lock = java.nio.channels.FileChannel.open(lockFile,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                     java.nio.channels.FileLock held = lock.lock()) {
                    catchUp();
                    ObjectNode event = Json.object();
                    event.put("seq", sequence + 1);
                    event.put("ts", Instant.now().toString());
                    event.put("runId", runId);
                    event.put("stage", stage);
                    event.put("actor", actor);
                    event.put("action", action);
                    event.set("details", Json.valueToTree(details == null ? Map.of() : details));
                    event.put("prevHash", lastHash);
                    String hash = Json.sha256(lastHash + Json.canonical(event));
                    event.put("hash", hash);
                    Files.writeString(file, Json.COMPACT.writeValueAsString(event) + "\n", StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    sequence++;
                    lastHash = hash;
                    knownSize = Files.size(file);
                    return event;
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** Takes the chain's end from the file when another writer has appended since this one last did. */
    private void catchUp() throws IOException {
        long size = Files.exists(file) ? Files.size(file) : 0;
        if (size == knownSize) {
            return;
        }
        List<JsonNode> existing = read(file);
        sequence = existing.isEmpty() ? 0 : existing.getLast().get("seq").asLong();
        lastHash = existing.isEmpty() ? GENESIS : existing.getLast().get("hash").asString();
        knownSize = size;
    }

    public static List<JsonNode> read(Path file) {
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            List<JsonNode> out = new ArrayList<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!line.isBlank()) {
                    out.add(Json.MAPPER.readTree(line));
                }
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @return empty if the chain is intact, otherwise a description of the first broken link */
    public static java.util.Optional<String> verify(Path file) {
        String prev = GENESIS;
        long expectedSeq = 1;
        for (JsonNode event : read(file)) {
            ObjectNode copy = (ObjectNode) event.deepCopy();
            String hash = copy.remove("hash").asString();
            if (event.get("seq").asLong() != expectedSeq) {
                return java.util.Optional.of("sequence gap at seq " + event.get("seq").asLong());
            }
            if (!prev.equals(copy.get("prevHash").asString())) {
                return java.util.Optional.of("prevHash mismatch at seq " + expectedSeq);
            }
            if (!Json.sha256(prev + Json.canonical(copy)).equals(hash)) {
                return java.util.Optional.of("content hash mismatch at seq " + expectedSeq);
            }
            prev = hash;
            expectedSeq++;
        }
        return java.util.Optional.empty();
    }
}
