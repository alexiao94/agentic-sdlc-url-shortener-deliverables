package com.acme.orchestrator.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.acme.orchestrator.OrchestratorService;
import com.acme.orchestrator.agents.llm.ModelRouter;
import com.acme.orchestrator.governance.ApprovalGateway;
import com.acme.orchestrator.governance.AuditLog;
import com.acme.orchestrator.model.ApprovalDecision;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.support.Json;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Oversight API (enabled with {@code serve}), used by the web console at {@code /}: start a build from a
 * request, follow runs, review pending checkpoints, record decisions, stop or resume runs.
 *
 * <p>Runs execute on one background worker, so the coordinator of one run never competes with another
 * for the same target; a run that pauses for a decision frees the worker. Authentication is out of scope
 * for the prototype: the server binds to localhost; a shared deployment puts it behind the
 * organisation's SSO, which then supplies the approver's identity.
 */
@RestController
@RequestMapping("/runs")
public class RunsController {

    private static final Logger log = LoggerFactory.getLogger(RunsController.class);

    private final OrchestratorService service;
    private final ModelRouter models;
    private final ExecutorService background = Executors.newSingleThreadExecutor();

    public RunsController(OrchestratorService service, ModelRouter models) {
        this.service = service;
        this.models = models;
    }

    /**
     * What the model pickers offer: the roles, each role's default, the providers policy allows and the
     * models pulled on the local Ollama server (empty if it is not running or not allowed).
     */
    @GetMapping("/models")
    public Map<String, Object> modelOptions() {
        return Map.of("roles", ModelRouter.ROLES, "defaults", models.defaults(),
                "allowedProviders", models.allowedProviders(), "localModels", models.localModels(),
                "repository", service.defaultRepository(), "releaseMode", service.releaseMode());
    }

    /** Runs, newest first, with the title of what each run was asked to do. */
    @GetMapping
    public List<Map<String, Object>> list() throws IOException {
        java.util.Comparator<RunState> newestFirst = java.util.Comparator.comparing(
                (RunState s) -> s.startedAt == null ? java.time.Instant.MAX : s.startedAt).reversed();
        return service.list().stream().sorted(newestFirst).map(s -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("runId", s.runId);
            m.put("status", s.status);
            m.put("reason", s.statusReason == null ? "" : s.statusReason);
            m.put("title", title(s));
            m.put("live", s.live);
            m.put("models", s.models);
            return m;
        }).toList();
    }

    /** Starts a build from a plain-language request; checkpoints wait for decisions made here. */
    @PostMapping("/build")
    public ResponseEntity<Map<String, String>> build(@RequestBody BuildRequest request) throws IOException {
        if (request == null || request.request() == null || request.request().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "the request is empty"));
        }
        RunState s = service.createFromPrompt(request.request(), ApprovalGateway.Mode.INBOX,
                request.target() == null || request.target().isBlank() ? null : Path.of(request.target()), null,
                models.validate(request.models()), request.repository());
        submit(s.runId, () -> service.execute(s.runId));
        return ResponseEntity.accepted().body(Map.of("runId", s.runId, "status", "started"));
    }

    /**
     * @param target     optional local folder to build in, instead of a repository
     * @param models     optional per-role models, {@code role -> provider:model}; unset roles use the defaults
     * @param repository optional GitHub repository, {@code owner/name}; a new name creates it at the first release.
     *                   Default: the configured repository
     */
    public record BuildRequest(String request, String target, Map<String, String> models, String repository) {

        public BuildRequest(String request, String target, Map<String, String> models) {
            this(request, target, models, null);
        }
    }

    @GetMapping("/{runId}")
    public RunState get(@PathVariable String runId) {
        return service.status(runId);
    }

    @GetMapping(value = "/{runId}/report", produces = "text/markdown")
    public String report(@PathVariable String runId) throws IOException {
        Path report = service.paths(runId).report();
        return Files.exists(report) ? Files.readString(report) : "(the report is written when the run pauses or ends)";
    }

    /** The latest version of every artifact (spec, design, plan, reports...): what the console shows per stage. */
    @GetMapping("/{runId}/artifacts")
    public Map<String, JsonNode> artifacts(@PathVariable String runId) throws InterruptedException {
        Path file = service.paths(runId).context();
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (!Files.exists(file)) {
            return out;
        }
        readJson(file).properties().forEach(e -> {
            JsonNode versions = e.getValue();
            if (versions.isArray() && !versions.isEmpty()) {
                out.put(e.getKey(), versions.get(versions.size() - 1).path("value"));
            }
        });
        return out;
    }

    /** The files of the run's staging workspace (build output excluded), with sizes. */
    @GetMapping("/{runId}/tree")
    public List<Map<String, Object>> tree(@PathVariable String runId) throws IOException {
        Path root = service.paths(runId).workspace();
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> !List.of(root.relativize(p).toString().replace('\\', '/').split("/")).contains("target"))
                    .sorted()
                    .map(p -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("path", root.relativize(p).toString().replace('\\', '/'));
                        m.put("size", p.toFile().length());
                        return m;
                    }).toList();
        }
    }

    /** One workspace file, as text, so a reviewer can read the code and migrations up for approval. */
    @GetMapping(value = "/{runId}/files", produces = "text/plain;charset=UTF-8")
    public ResponseEntity<String> file(@PathVariable String runId, @RequestParam String path) throws IOException {
        Path root = service.paths(runId).workspace().toAbsolutePath().normalize();
        String clean = path.replace('\\', '/');
        if (clean.startsWith("/") || clean.contains(":") || List.of(clean.split("/")).contains("..")) {
            return ResponseEntity.badRequest().body("unsafe path");
        }
        Path f = root.resolve(clean).normalize();
        if (!f.startsWith(root) || !Files.isRegularFile(f)) {
            return ResponseEntity.notFound().build();
        }
        if (Files.size(f) > 400_000) {
            return ResponseEntity.ok("(file too large to show: " + Files.size(f) + " bytes)");
        }
        return ResponseEntity.ok(Files.readString(f));
    }

    /** Tokens per stage, summed over its executions, from the provenance recorded with each model output. */
    @GetMapping("/{runId}/usage")
    public List<Map<String, Object>> usage(@PathVariable String runId) {
        Map<String, Map<String, Object>> byStage = new LinkedHashMap<>();
        java.util.regex.Pattern kv = java.util.regex.Pattern.compile("(in|out|cacheRead|cacheWrite)=(\\d+)");
        for (JsonNode e : AuditLog.read(service.paths(runId).audit())) {
            JsonNode prov = e.path("details").path("provenance");
            if (!e.path("action").asString().equals("stage.output") || prov.isMissingNode()) {
                continue;
            }
            Map<String, Object> row = byStage.computeIfAbsent(e.path("stage").asString(), s -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("stage", s);
                m.put("outputs", 0L);
                m.put("in", 0L);
                m.put("out", 0L);
                m.put("cacheRead", 0L);
                m.put("cacheWrite", 0L);
                m.put("turns", 0L);
                return m;
            });
            row.put("provider", prov.path("provider").asString(""));
            row.put("model", prov.path("model").asString(""));
            row.merge("outputs", 1L, (a, b) -> (Long) a + (Long) b);
            var m = kv.matcher(prov.path("tokens").asString(""));
            while (m.find()) {
                row.merge(m.group(1), Long.parseLong(m.group(2)), (a, b) -> (Long) a + (Long) b);
            }
            String turns = prov.path("turns").asString("0");
            row.merge("turns", turns.matches("\\d+") ? Long.parseLong(turns) : 0L, (a, b) -> (Long) a + (Long) b);
        }
        return List.copyOf(byStage.values());
    }

    /** context.json is replaced atomically while a run executes; on Windows a read can briefly collide. */
    private static JsonNode readJson(Path file) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return Json.MAPPER.readTree(file.toFile());
            } catch (tools.jackson.core.JacksonException e) {
                if (attempt >= 20) {
                    throw e;
                }
                Thread.sleep(25);
            }
        }
    }

    /**
     * The run's dependency graph, for the console's graph view: every stage in execution order, with what it
     * depends on, the stage it reopens when it fails, whether it is a checkpoint, and where it stands now.
     * Includes the stages re-planning added (one per planned task, a clarification step).
     */
    @GetMapping("/{runId}/graph")
    public Map<String, Object> graph(@PathVariable String runId) {
        RunState state = service.status(runId);
        var graph = service.graph(runId);
        Map<String, RunState.StageState> stages = state.stages;
        java.util.Set<String> inserted = new java.util.HashSet<>();
        state.insertedStages.forEach(s -> inserted.add(s.id()));
        List<Map<String, Object>> nodes = graph.topologicalOrder().stream().map(id -> {
            var spec = graph.stage(id);
            RunState.StageState st = stages.get(id);
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", id);
            n.put("agent", spec.agent());
            n.put("dependsOn", spec.dependsOn());
            n.put("reopens", spec.onFailure() == null ? null : spec.onFailure().reopen());
            n.put("approval", spec.approval().name());
            n.put("risk", spec.risk().name());
            n.put("gates", Map.of("entry", spec.entryGates(), "exit", spec.exitGates()));
            n.put("addedByReplanning", inserted.contains(id));
            n.put("status", st == null ? RunState.StageStatus.PENDING.name() : st.status.name());
            n.put("attempts", st == null ? 0 : st.attempts);
            n.put("maxAttempts", spec.maxAttempts());
            n.put("executions", st == null ? 0 : st.executions);
            n.put("usedFallback", st != null && st.usedFallback);
            n.put("lastError", st == null || st.lastError == null ? "" : st.lastError);
            return n;
        }).toList();
        return Map.of("runId", runId, "status", state.status.name(), "nodes", nodes);
    }

    /**
     * Everything one stage execution exchanged with its model: prompt, brief, tool calls and results, reasoning
     * summaries, replies. {@code execution} defaults to the stage's latest. Empty for stages that use no model.
     */
    @GetMapping("/{runId}/transcript")
    public Map<String, Object> transcript(@PathVariable String runId, @RequestParam String stage,
                                          @RequestParam(required = false) Integer execution) {
        RunState state = service.status(runId);
        RunState.StageState st = state.stages.get(stage);
        if (st == null) {
            throw new IllegalArgumentException("run " + runId + " has no stage '" + stage + "'");
        }
        int which = execution == null ? st.executions : execution;
        if (which < 1 || which > st.executions) {
            throw new IllegalArgumentException("stage '" + stage + "' has run " + st.executions + " time(s)");
        }
        // The stage id comes from the run's own state, so the path cannot leave the run directory.
        var file = com.acme.orchestrator.agents.Transcript.file(service.paths(runId).root().resolve("transcripts"), stage, which);
        return Map.of("stage", stage, "execution", which, "executions", st.executions,
                "entries", com.acme.orchestrator.agents.Transcript.read(file));
    }

    /**
     * What each agent is doing or last did: for every stage that has run, its latest execution's progress feed
     * (the last {@code limit} steps, oldest first). Running stages first, then the most recently active.
     */
    @GetMapping("/{runId}/activity")
    public List<Map<String, Object>> activity(@PathVariable String runId, @RequestParam(defaultValue = "30") int limit)
            throws IOException {
        RunState state = service.status(runId);
        Path dir = service.paths(runId).activity();
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        state.stages.forEach((id, st) -> {
            if (st.executions < 1) {
                return;
            }
            var entries = com.acme.orchestrator.agents.ActivityLog.read(
                    com.acme.orchestrator.agents.ActivityLog.file(dir, id, st.executions), Math.max(1, Math.min(limit, 500)));
            if (entries.isEmpty()) {
                return;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("stage", id);
            m.put("status", st.status);
            m.put("execution", st.executions);
            m.put("attempt", st.attempts);
            m.put("last", entries.getLast().ts());
            m.put("entries", com.acme.orchestrator.agents.ActivityLog.asMaps(entries));
            out.add(m);
        });
        out.sort(java.util.Comparator.comparing((Map<String, Object> m) -> m.get("status") != RunState.StageStatus.RUNNING)
                .thenComparing(m -> (String) m.get("last"), java.util.Comparator.reverseOrder()));
        return out;
    }

    /** The last {@code limit} audit events: what the run and its reviewers did, most recent last. */
    @GetMapping("/{runId}/audit")
    public List<JsonNode> audit(@PathVariable String runId, @RequestParam(defaultValue = "40") int limit) {
        List<JsonNode> events = AuditLog.read(service.paths(runId).audit());
        return events.subList(Math.max(0, events.size() - Math.max(1, limit)), events.size());
    }

    /** Pending checkpoints: what is being approved, with a readable summary and the full detail. */
    @GetMapping("/{runId}/approvals")
    public List<JsonNode> pending(@PathVariable String runId) {
        RunState s = service.status(runId);
        return s.stages.values().stream().filter(st -> st.status == RunState.StageStatus.AWAITING_APPROVAL)
                .map(st -> {
                    ObjectNode request = (ObjectNode) Json.MAPPER.readTree(service.paths(runId).root()
                            .resolve("approvals").resolve(st.id + ".request.json").toFile());
                    request.put("rendered", ApprovalGateway.render(request.path("details")));
                    return (JsonNode) request;
                }).toList();
    }

    @PostMapping("/{runId}/approvals/{stage}")
    public ResponseEntity<Map<String, String>> decide(@PathVariable String runId, @PathVariable String stage,
                                                      @RequestBody ApprovalDecision decision) {
        if (decision.approver() == null || decision.approver().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "approver is required"));
        }
        if (PullRequestWatcher.MERGE_STAGE.equals(stage) && service.status(runId).releasesByPullRequest()) {
            return ResponseEntity.badRequest().body(Map.of("error", "this checkpoint is decided on GitHub: merge the "
                    + "pull request to release, or close it to stop"));
        }
        return record(runId, stage, decision);
    }

    /** Records a decision and resumes the run; also how the pull request watcher reports a merge or close. */
    ResponseEntity<Map<String, String>> record(String runId, String stage, ApprovalDecision decision) {
        service.approve(runId, stage, decision);
        submit(runId, () -> service.resume(runId, decision.approver()));
        return ResponseEntity.accepted().body(Map.of("status", "decision recorded; run resuming"));
    }

    @PostMapping("/{runId}/stop")
    public Map<String, String> stop(@PathVariable String runId, @RequestParam String by,
                                    @RequestParam(defaultValue = "manual stop") String reason) throws IOException {
        service.stop(runId, by, reason);
        return Map.of("status", "kill switch engaged");
    }

    /** The run's model per role (its own choice or the default), and changes asked for but not yet picked up. */
    @GetMapping("/{runId}/models")
    public Map<String, Object> runModels(@PathVariable String runId) {
        RunState s = service.status(runId);
        Map<String, String> effective = new LinkedHashMap<>(models.defaults());
        if (s.models != null) {
            effective.putAll(s.models);
        }
        return Map.of("models", effective, "chosen", s.models == null ? Map.of() : s.models,
                "defaults", models.defaults(), "pending", service.pendingModelChanges(runId));
    }

    /**
     * Changes models while the run is under way: {@code role -> provider:model}, or an empty value for the
     * default. Stages started from now on use them, retries included; a running stage keeps its model and
     * approved artifacts stay as they are. Same checks as at the start (known roles, allowed providers).
     */
    @PutMapping("/{runId}/models")
    public ResponseEntity<Map<String, Object>> changeModels(@PathVariable String runId, @RequestParam String by,
                                                            @RequestBody Map<String, String> changes) {
        if (by == null || by.isBlank()) {
            throw new IllegalArgumentException("say who is changing the models (by)");
        }
        Map<String, String> checked = new LinkedHashMap<>();
        (changes == null ? Map.<String, String>of() : changes).forEach((role, model) -> {
            if (!ModelRouter.ROLES.contains(role)) {
                throw new IllegalArgumentException("unknown agent role '" + role + "': one of " + ModelRouter.ROLES);
            }
            checked.put(role, model == null || model.isBlank() ? "" : models.validate(Map.of(role, model)).get(role));
        });
        Map<String, String> waiting = service.changeModels(runId, by.strip(), checked);
        return ResponseEntity.accepted().body(Map.of("status", "applies to the next stages", "pending", waiting));
    }

    @PostMapping("/{runId}/resume")
    public ResponseEntity<Map<String, String>> resume(@PathVariable String runId, @RequestParam String by) {
        submit(runId, () -> service.resume(runId, by));
        return ResponseEntity.accepted().contentType(MediaType.APPLICATION_JSON).body(Map.of("status", "resuming"));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    ResponseEntity<Map<String, String>> bad(RuntimeException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @PreDestroy
    void shutdown() {
        background.shutdown();
    }

    /** For tests: stop accepting work and wait for what was submitted to finish. */
    boolean drain(long seconds) throws InterruptedException {
        background.shutdown();
        return background.awaitTermination(seconds, java.util.concurrent.TimeUnit.SECONDS);
    }

    private interface RunWork {
        RunState run() throws Exception;
    }

    /** Runs coordinator work in the background; a failure is logged (the run itself records it too). */
    private void submit(String runId, RunWork work) {
        background.submit(() -> {
            try {
                work.run();
            } catch (Exception e) {
                log.error("[{}] background execution failed", runId, e);
            }
        });
    }

    private String title(RunState s) {
        try {
            return OrchestratorService.loadScenario(Path.of(s.scenarioPath)).title();
        } catch (RuntimeException e) {
            return s.scenarioId;
        }
    }
}
