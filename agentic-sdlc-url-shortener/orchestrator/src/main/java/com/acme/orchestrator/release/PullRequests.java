package com.acme.orchestrator.release;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.acme.orchestrator.support.CommandRunner;
import com.acme.orchestrator.support.Json;
import tools.jackson.databind.JsonNode;

/** Reads a pull request's state and CI checks from GitHub through the {@code gh} CLI. */
public final class PullRequests {

    private final CommandRunner commands;
    private final Path workingDir;

    public PullRequests(CommandRunner commands, Path workingDir) {
        this.commands = commands;
        this.workingDir = workingDir;
    }

    /**
     * @param state       OPEN, MERGED or CLOSED
     * @param checks      overall CI result: passing, failing, pending or none
     * @param failedChecks names of failed checks
     */
    public record Status(String url, int number, String state, String mergedBy, String mergeCommit,
                         String reviewDecision, String checks, List<String> failedChecks) {

        public boolean merged() {
            return "MERGED".equals(state);
        }

        public boolean closedUnmerged() {
            return "CLOSED".equals(state);
        }
    }

    public Status view(String url) {
        String json = commands.require(workingDir, "gh", "pr", "view", url, "--json",
                "url,number,state,mergedBy,mergeCommit,reviewDecision,statusCheckRollup");
        return parse(Json.MAPPER.readTree(json));
    }

    static Status parse(JsonNode pr) {
        List<String> failed = new ArrayList<>();
        int pending = 0;
        int total = 0;
        for (JsonNode c : pr.path("statusCheckRollup")) {
            total++;
            // Check runs carry status + conclusion; commit statuses carry state.
            String status = c.path("status").asString("COMPLETED");
            String outcome = c.path("conclusion").asString(c.path("state").asString(""));
            String name = c.path("name").asString(c.path("context").asString("check"));
            if (!"COMPLETED".equals(status) || outcome.isEmpty() || "PENDING".equals(outcome) || "EXPECTED".equals(outcome)) {
                pending++;
            } else if (!List.of("SUCCESS", "NEUTRAL", "SKIPPED").contains(outcome)) {
                failed.add(name);
            }
        }
        String checks = total == 0 ? "none" : !failed.isEmpty() ? "failing" : pending > 0 ? "pending" : "passing";
        return new Status(pr.path("url").asString(), pr.path("number").asInt(), pr.path("state").asString(),
                pr.path("mergedBy").path("login").asString(null), pr.path("mergeCommit").path("oid").asString(null),
                pr.path("reviewDecision").asString(""), checks, failed);
    }
}
