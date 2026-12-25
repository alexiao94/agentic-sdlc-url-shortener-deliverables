package com.acme.orchestrator.engine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.acme.orchestrator.model.Artifact;
import com.acme.orchestrator.support.Json;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

/**
 * Cross-stage context: every artifact version ever produced, with its
 * producer and the exact input versions it was derived from. Nothing is
 * overwritten, so any output can be traced back to the requirement text and
 * the human decisions that shaped it.
 */
public final class ContextStore {

    private final Path file;
    private final Map<String, List<Artifact>> versions;

    private ContextStore(Path file, Map<String, List<Artifact>> versions) {
        this.file = file;
        this.versions = versions;
    }

    public static ContextStore open(Path file) {
        if (Files.exists(file)) {
            Map<String, List<Artifact>> loaded = Json.MAPPER.readValue(file.toFile(), new TypeReference<>() {
            });
            return new ContextStore(file, new LinkedHashMap<>(loaded));
        }
        return new ContextStore(file, new LinkedHashMap<>());
    }

    public synchronized Artifact put(String key, String producer, int attempt, Map<String, String> derivedFrom,
                                     JsonNode value) {
        List<Artifact> history = versions.computeIfAbsent(key, k -> new ArrayList<>());
        Artifact artifact = new Artifact(key, history.size() + 1, producer, attempt, Json.hash(value), Instant.now(),
                Map.copyOf(derivedFrom), value);
        history.add(artifact);
        save();
        return artifact;
    }

    public synchronized Optional<Artifact> latest(String key) {
        List<Artifact> history = versions.get(key);
        return history == null || history.isEmpty() ? Optional.empty() : Optional.of(history.getLast());
    }

    public synchronized Optional<JsonNode> value(String key) {
        return latest(key).map(Artifact::value);
    }

    public synchronized List<Artifact> history(String key) {
        return List.copyOf(versions.getOrDefault(key, List.of()));
    }

    public synchronized Map<String, List<Artifact>> all() {
        Map<String, List<Artifact>> copy = new LinkedHashMap<>();
        versions.forEach((k, v) -> copy.put(k, List.copyOf(v)));
        return copy;
    }

    private void save() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Json.MAPPER.writeValue(tmp.toFile(), versions);
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
