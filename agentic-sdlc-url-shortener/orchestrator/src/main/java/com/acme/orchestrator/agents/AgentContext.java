package com.acme.orchestrator.agents;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.acme.orchestrator.engine.ContextStore;
import com.acme.orchestrator.model.ScenarioSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

/**
 * Everything an agent may see for one execution.
 *
 * @param execution 1-based count of executions of this stage in the run (across retries and re-plans)
 * @param attempt   1-based attempt within the current cycle
 * @param files     immutable snapshot of the workspace source tree taken when the stage started, so agents
 *                  running in parallel never observe a half-applied change or a rollback in progress
 * @param feedback  why previous attempts failed: test failures, findings, reviewer comments, amendments
 * @param activity  where the agent reports what it is doing, for people watching the run
 */
public record AgentContext(String runId, String stage, int execution, int attempt, ScenarioSpec scenario,
                           Map<String, String> files, ContextStore context, List<String> feedback, Path scratchDir,
                           Map<String, String> settings, ActivityLog activity) {

    public AgentContext {
        files = Map.copyOf(files);
        activity = activity == null ? ActivityLog.NONE : activity;
    }

    /** Without a progress feed. */
    public AgentContext(String runId, String stage, int execution, int attempt, ScenarioSpec scenario,
                        Map<String, String> files, ContextStore context, List<String> feedback, Path scratchDir,
                        Map<String, String> settings) {
        this(runId, stage, execution, attempt, scenario, files, context, feedback, scratchDir, settings, ActivityLog.NONE);
    }

    public Optional<JsonNode> artifact(String key) {
        return context.value(key);
    }

    /** The scenario's replay fixture for this agent: recorded, reviewed output used in --offline mode and as fallback. */
    public JsonNode replay(String section) {
        JsonNode pb = scenario.replay();
        return pb == null || pb.get(section) == null ? MissingNode.getInstance() : pb.get(section);
    }

    public List<String> amendments() {
        return feedback.stream().filter(f -> f.startsWith(AMENDMENT_PREFIX))
                .map(f -> f.substring(AMENDMENT_PREFIX.length())).toList();
    }

    public static final String AMENDMENT_PREFIX = "AMENDMENT: ";
}
