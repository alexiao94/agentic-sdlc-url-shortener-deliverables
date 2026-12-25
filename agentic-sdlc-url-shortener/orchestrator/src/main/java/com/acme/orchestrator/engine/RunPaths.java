package com.acme.orchestrator.engine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.support.Json;

/** Layout of a run directory: everything a reviewer or auditor needs is in one place. */
public record RunPaths(Path root) {

    public Path state() {
        return root.resolve("state.json");
    }

    public Path context() {
        return root.resolve("context.json");
    }

    public Path audit() {
        return root.resolve("audit.jsonl");
    }

    public Path workspace() {
        return root.resolve("workspace");
    }

    public Path snapshots() {
        return root.resolve("snapshots");
    }

    public Path scratch() {
        return root.resolve("scratch");
    }

    /** What each agent is doing: one progress feed per stage execution ({@code <stage>-<execution>.jsonl}). */
    public Path activity() {
        return root.resolve("activity");
    }

    /** Kill switch: create this file to safe-stop a running run. */
    public Path stopFile() {
        return root.resolve("STOP");
    }

    public Path graph() {
        return root.resolve("graph.mmd");
    }

    public Path report() {
        return root.resolve("REPORT.md");
    }

    public Path metrics() {
        return root.resolve("metrics.json");
    }

    public Path patch() {
        return root.resolve("changes.patch");
    }

    /**
     * Atomic replace (write a temp file, rename it over the old one). On Windows a rename can briefly collide
     * with a reader that has the file open (the web console polls it), so both sides retry for a moment
     * instead of failing a run or a request.
     */
    public static void saveState(RunPaths paths, RunState state) {
        try {
            Files.createDirectories(paths.root());
            Path tmp = paths.root().resolve("state.json.tmp");
            Json.MAPPER.writeValue(tmp.toFile(), state);
            for (int attempt = 1; ; attempt++) {
                try {
                    Files.move(tmp, paths.state(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    return;
                } catch (java.nio.file.FileSystemException e) { // includes AccessDeniedException
                    if (attempt >= RETRIES) {
                        throw e;
                    }
                    pause();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static RunState loadState(RunPaths paths) {
        for (int attempt = 1; ; attempt++) {
            try {
                return Json.MAPPER.readValue(paths.state().toFile(), RunState.class);
            } catch (tools.jackson.core.JacksonException e) {
                if (attempt >= RETRIES || !Files.exists(paths.state())) {
                    throw e;
                }
                pause();
            }
        }
    }

    private static final int RETRIES = 20;

    private static void pause() {
        try {
            Thread.sleep(25);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for state.json", e);
        }
    }
}
