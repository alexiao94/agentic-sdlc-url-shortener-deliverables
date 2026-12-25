package com.acme.orchestrator.web;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.OrchestratorService;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.release.PullRequests;
import com.acme.orchestrator.support.CommandRunner;
import com.acme.orchestrator.support.Json;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Where a release is beyond the sandbox: the pull request a run opened (live from GitHub: state and CI checks)
 * and what is actually deployed (the running container's image labels: version and commit, set by the deploy
 * workflow, and its health). The console shows both, so "released" means merged and running, not "approved".
 */
@RestController
public class ReleaseController {

    private final OrchestratorService service;
    private final CommandRunner commands;
    private final String container;

    public ReleaseController(OrchestratorService service, CommandRunner commands,
                             @Value("${orchestrator.deployment.container:url_shortener-shortener-1}") String container) {
        this.service = service;
        this.commands = commands;
        this.container = container;
    }

    /** The run's pull request, read live from GitHub; {@code {"pullRequest": false}} if it released another way. */
    @GetMapping("/runs/{runId}/pull-request")
    public Map<String, Object> pullRequest(@PathVariable String runId) {
        RunState s = service.status(runId);
        Map<String, Object> out = new LinkedHashMap<>();
        if (s.promotion == null || s.promotion.get("url") == null) {
            out.put("pullRequest", false);
            out.put("releaseMode", s.releasesByPullRequest() ? "pull-request" : "directory");
            return out;
        }
        out.put("pullRequest", true);
        out.putAll(s.promotion);
        try {
            PullRequests.Status pr = new PullRequests(commands, Path.of(".")).view(String.valueOf(s.promotion.get("url")));
            out.put("state", pr.state());
            out.put("checks", pr.checks());
            out.put("failedChecks", pr.failedChecks());
            out.put("mergedBy", pr.mergedBy());
            out.put("mergeCommit", pr.mergeCommit());
        } catch (RuntimeException e) {
            out.put("state", "unknown");
            out.put("error", e.getMessage());
        }
        return out;
    }

    /** The deployed service: container state, health, and the version and commit its image was built from. */
    @GetMapping("/deployment")
    public Map<String, Object> deployment() {
        Map<String, Object> out = new LinkedHashMap<>();
        // The running container of the default repository's service, found by the title label our images carry;
        // else the configured container name (older images have no labels).
        String repo = service.defaultRepository();
        String name = container;
        if (!repo.isBlank()) {
            CommandRunner.Result ps = commands.run(Path.of("."), Duration.ofSeconds(10), List.of("docker", "ps", "--filter",
                    "label=org.opencontainers.image.title=" + repo.substring(repo.indexOf('/') + 1), "--format", "{{.Names}}"));
            if (ps.ok() && !ps.output().isBlank()) {
                name = ps.output().strip().lines().findFirst().orElse(container);
            }
        }
        out.put("container", name);
        out.put("repository", repo);
        CommandRunner.Result r = commands.run(Path.of("."), Duration.ofSeconds(10), List.of("docker", "inspect",
                "--format", "{{json .}}", name));
        if (!r.ok()) {
            out.put("running", false);
            out.put("detail", r.output().contains("No such") ? "not deployed" : r.output().strip());
            return out;
        }
        JsonNode c = Json.MAPPER.readTree(r.output());
        JsonNode labels = c.path("Config").path("Labels");
        out.put("running", c.path("State").path("Running").asBoolean());
        out.put("health", c.path("State").path("Health").path("Status").asString("unknown"));
        out.put("startedAt", c.path("State").path("StartedAt").asString(""));
        out.put("image", c.path("Config").path("Image").asString(""));
        // Only trust labels our Dockerfile set: an older image inherits the base image's (e.g. the OS version).
        boolean ours = !labels.path("org.opencontainers.image.revision").asString("").isEmpty()
                && !labels.path("org.opencontainers.image.title").asString("").isEmpty()
                && (repo.isBlank() || repo.endsWith("/" + labels.path("org.opencontainers.image.title").asString("")));
        out.put("version", ours ? labels.path("org.opencontainers.image.version").asString("local") : "local build");
        out.put("revision", ours ? labels.path("org.opencontainers.image.revision").asString("local") : "local");
        out.put("source", ours ? labels.path("org.opencontainers.image.source").asString("") : "");
        return out;
    }
}
