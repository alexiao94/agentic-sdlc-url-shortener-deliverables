package com.acme.orchestrator.agents;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import com.acme.orchestrator.engine.ContextStore;
import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.model.RunState;

/**
 * Marker for agents whose stage, once approved, promotes the workspace out of the sandbox. Promotion is the
 * only action that leaves the sandbox, so it is always behind a human approval and an optimistic-concurrency
 * check: it is refused if the target changed since the run started, rather than overwriting someone's work.
 */
public interface Promoting {

    /** How an approved release leaves the sandbox. */
    @FunctionalInterface
    interface Promoter {
        /** @return what was done, recorded in the audit log and the run state */
        Map<String, Object> promote(RunState state, Workspace workspace, ContextStore context);
    }

    /** Copies the workspace into the target folder. For offline demos and scenario runs. */
    final class DirectoryPromoter implements Promoter {

        @Override
        public Map<String, Object> promote(RunState state, Workspace workspace, ContextStore context) {
            Path target = Path.of(state.targetPath);
            String current = Workspace.treeHash(target);
            if (!current.equals(state.baselineHash)) {
                throw new IllegalStateException("target " + target + " changed since the run started (expected tree "
                        + state.baselineHash.substring(0, 12) + ", found " + current.substring(0, 12) + ")");
            }
            try {
                Files.createDirectories(target);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            Workspace.mirror(workspace.root(), target);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("mode", "directory");
            out.put("target", target.toString());
            out.put("fromTree", state.baselineHash);
            out.put("toTree", Workspace.treeHash(target));
            out.put("at", Instant.now().toString());
            return out;
        }
    }
}
