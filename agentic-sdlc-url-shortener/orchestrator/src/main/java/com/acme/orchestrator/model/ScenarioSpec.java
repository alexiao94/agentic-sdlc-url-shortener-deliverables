package com.acme.orchestrator.model;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

/**
 * A requirement plus the governed workflow that turns it into a reviewable change.
 *
 * @param baseline    {@code empty} (greenfield) or {@code target} (start from the promotion target's current state)
 * @param conventions the product's engineering rules for model-backed agents: a Markdown file, relative to the
 *                    scenario file; optional
 * @param replay      recorded, reviewed agent outputs (replay fixtures) used in --offline mode, as live-agent
 *                    fallback and in tests
 */
public record ScenarioSpec(
        String id,
        String type,
        String title,
        String requirement,
        String baseline,
        String conventions,
        Autonomy autonomy,
        List<StageSpec> stages,
        Approvals approvals,
        JsonNode replay,
        Path directory) {

    public ScenarioSpec withDirectory(Path dir) {
        return new ScenarioSpec(id, type, title, requirement, baseline, conventions, autonomy, stages, approvals,
                replay, dir);
    }

    /** Where the conventions file is, resolved against the scenario's directory. */
    public java.util.Optional<Path> conventionsPath() {
        if (conventions == null || conventions.isBlank()) {
            return java.util.Optional.empty();
        }
        Path base = directory == null ? Path.of(".") : directory;
        return java.util.Optional.of(base.resolve(conventions).normalize());
    }

    public Autonomy autonomyOrDefault() {
        return autonomy == null ? Autonomy.DEFAULT : autonomy;
    }

    /**
     * Autonomy boundaries: what agents may do without a human.
     *
     * @param maxStageExecutions safe-stop budget on total stage executions
     * @param maxWallClockSeconds safe-stop budget on run duration
     * @param retryBackoffMillis base for exponential backoff between attempts
     * @param writeScopes per-agent path globs the agent may change; anything else is blocked
     * @param maxChangedLines change-size limit above which a human must approve
     */
    public record Autonomy(Integer maxStageExecutions, Integer maxWallClockSeconds, Integer retryBackoffMillis,
                           Map<String, List<String>> writeScopes, Integer maxChangedLines) {
        public static final Autonomy DEFAULT = new Autonomy(null, null, null, null, null);

        public int stageBudget() {
            return maxStageExecutions == null ? 40 : maxStageExecutions;
        }

        public int wallClockSeconds() {
            return maxWallClockSeconds == null ? 1800 : maxWallClockSeconds;
        }

        public int backoffMillis() {
            return retryBackoffMillis == null ? 250 : retryBackoffMillis;
        }

        public int changedLinesLimit() {
            return maxChangedLines == null ? 2500 : maxChangedLines;
        }

        /** A live variant ({@code implementer-llm}) has exactly the write scope of the role it stands in for. */
        public List<String> scopeFor(String agent) {
            if (writeScopes == null) {
                return List.of();
            }
            String role = agent.endsWith("-llm") ? agent.substring(0, agent.length() - 4) : agent;
            return writeScopes.getOrDefault(agent, writeScopes.getOrDefault(role, List.of()));
        }
    }

    /**
     * Pre-recorded human decisions, keyed by stage, consumed in order (scripted mode).
     *
     * @param standing pre-authorised decisions a named owner grants for a stage once its recorded
     *                 decisions are used up (like an ITIL standard change). Live runs make an unknown
     *                 number of attempts; without a standing decision the run pauses for a human.
     */
    public record Approvals(Map<String, List<ApprovalDecision>> decisions, Map<String, ApprovalDecision> standing) {
        public Approvals(Map<String, List<ApprovalDecision>> decisions) {
            this(decisions, null);
        }
    }

    /** Live variant: each role with a model-backed agent runs it first, with the replay agent as fallback. */
    public ScenarioSpec live(Map<String, String> liveAgents) {
        List<StageSpec> mapped = stages.stream().map(s -> !liveAgents.containsKey(s.agent()) ? s
                : new StageSpec(s.id(), liveAgents.get(s.agent()), s.agent(), s.dependsOn(), s.entryGates(),
                        s.exitGates(), s.approval(), s.risk(), s.maxAttempts(), s.timeoutSeconds(), s.onFailure()))
                .toList();
        return new ScenarioSpec(id, type, title, requirement, baseline, conventions, autonomy, mapped, approvals,
                replay, directory);
    }
}
