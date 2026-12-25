package com.acme.orchestrator.engine;

import com.acme.orchestrator.support.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * A person's change to a run's models while it is under way: {@code role -> provider:model}, or an empty
 * value to return the role to the configured default.
 *
 * <p>Like the kill switch, the request is a file in the run directory ({@code models.change.json}), so it
 * reaches a run whether or not it is executing: a running coordinator picks it up between scheduling steps,
 * a paused or stopped run when it continues. Stages already running keep the model they started with; every
 * stage started afterwards, retries included, uses the new one. Approved artifacts are not redone.
 */
public final class ModelChanges {

    private ModelChanges() {
    }

    /** The waiting request, merged with any earlier one not yet picked up (the later choice per role wins). */
    public static synchronized Map<String, String> request(RunPaths paths, String by, Map<String, String> changes) {
        Map<String, String> merged = new LinkedHashMap<>(pending(paths));
        merged.putAll(changes);
        try {
            Path tmp = paths.root().resolve("models.change.json.tmp");
            Json.MAPPER.writeValue(tmp.toFile(), Map.of("by", by, "models", merged));
            Files.move(tmp, file(paths), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return merged;
    }

    /** The changes waiting to be applied; empty if none. */
    public static Map<String, String> pending(RunPaths paths) {
        Path f = file(paths);
        if (!Files.exists(f)) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        read(f).path("models").properties().forEach(e -> out.put(e.getKey(), e.getValue().asString("")));
        return out;
    }

    /** What was applied, and who asked for it. */
    record Applied(String by, Map<String, String> changes) {
    }

    /**
     * Applies the waiting request to {@code models} (the run's choices) and removes it.
     *
     * @return what was applied, with no changes if nothing was waiting
     */
    static synchronized Applied take(RunPaths paths, Map<String, String> models) {
        Map<String, String> changes = pending(paths);
        if (changes.isEmpty()) {
            return new Applied("", changes);
        }
        String by = read(file(paths)).path("by").asString("unknown");
        changes.forEach((role, model) -> {
            if (model == null || model.isBlank()) {
                models.remove(role);
            } else {
                models.put(role, model);
            }
        });
        try {
            Files.deleteIfExists(file(paths));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Applied(by, changes);
    }

    private static Path file(RunPaths paths) {
        return paths.root().resolve("models.change.json");
    }

    private static JsonNode read(Path f) {
        try {
            return Json.MAPPER.readTree(Files.readString(f));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
