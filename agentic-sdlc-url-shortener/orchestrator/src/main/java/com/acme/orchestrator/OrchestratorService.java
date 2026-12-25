package com.acme.orchestrator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.Promoting;
import com.acme.orchestrator.agents.deterministic.MergeGate;
import com.acme.orchestrator.release.PullRequestPromoter;
import com.acme.orchestrator.release.Repositories;
import com.acme.orchestrator.support.CommandRunner;
import com.acme.orchestrator.agents.llm.ModelRouter;
import com.acme.orchestrator.engine.ModelChanges;
import com.acme.orchestrator.engine.RunExecution;
import com.acme.orchestrator.engine.RunPaths;
import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.governance.ApprovalGateway;
import com.acme.orchestrator.governance.AuditLog;
import com.acme.orchestrator.governance.MetricsCalculator;
import com.acme.orchestrator.governance.PolicyEngine;
import com.acme.orchestrator.model.ApprovalDecision;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.model.ScenarioSpec;
import com.acme.orchestrator.report.ReportWriter;
import com.acme.orchestrator.support.Json;
import com.acme.orchestrator.support.MavenRunner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Entry point for starting, resuming, approving, stopping and inspecting runs. */
@Service
public class OrchestratorService {

    private final Map<String, Agent> agents;
    private final PolicyEngine policy;
    private final MavenRunner maven;
    private final Path runsDir;
    private final Path defaultTarget;
    private final Path defaultConventions;
    private final int parallelism;
    private final String releaseMode;
    private final String baseBranch;
    private final CommandRunner commands;
    private final String defaultRepository;
    private final Repositories repositories;

    public OrchestratorService(List<Agent> agentBeans, PolicyEngine policy, MavenRunner maven, String runsDir,
                               String target, int parallelism) {
        this(agentBeans, policy, maven, runsDir, target, "scenarios/conventions.md", parallelism, "directory", "main",
                CommandRunner.SYSTEM);
    }

    public OrchestratorService(List<Agent> agentBeans, PolicyEngine policy, MavenRunner maven, String runsDir,
                               String target, String conventions, int parallelism) {
        this(agentBeans, policy, maven, runsDir, target, conventions, parallelism, "directory", "main",
                CommandRunner.SYSTEM);
    }

    public OrchestratorService(List<Agent> agentBeans, PolicyEngine policy, MavenRunner maven, String runsDir,
                               String target, String conventions, int parallelism, String releaseMode,
                               String baseBranch, CommandRunner commands) {
        this(agentBeans, policy, maven, runsDir, target, conventions, parallelism, releaseMode, baseBranch, commands,
                "", new Repositories(commands, Path.of(runsDir).resolveSibling("repos")));
    }

    /** The repository {@code build} changes when a request names neither a repository nor a folder. */
    public String defaultRepository() {
        return defaultRepository;
    }

    public String releaseMode() {
        return releaseMode;
    }

    /**
     * @param conventions the product's engineering rules used by {@code build} unless a run names others
     * @param releaseMode how {@code build} runs release: {@code pull-request} (a PR on the target's repository,
     *                    merged on GitHub) or {@code directory} (copied into the target folder)
     */
    @org.springframework.beans.factory.annotation.Autowired
    public OrchestratorService(List<Agent> agentBeans, PolicyEngine policy, MavenRunner maven,
                               @Value("${orchestrator.runs-dir:runs}") String runsDir,
                               @Value("${orchestrator.target:shortener-service}") String target,
                               @Value("${orchestrator.conventions:scenarios/conventions.md}") String conventions,
                               @Value("${orchestrator.parallelism:4}") int parallelism,
                               @Value("${orchestrator.release.mode:directory}") String releaseMode,
                               @Value("${orchestrator.release.base-branch:main}") String baseBranch,
                               CommandRunner commands,
                               @Value("${orchestrator.repository:}") String defaultRepository,
                               Repositories repositories) {
        this.agents = agentBeans.stream().collect(Collectors.toMap(Agent::name, Function.identity()));
        this.policy = policy;
        this.maven = maven;
        this.runsDir = Path.of(runsDir).toAbsolutePath().normalize();
        this.defaultTarget = Path.of(target).toAbsolutePath().normalize();
        this.defaultConventions = Path.of(conventions).toAbsolutePath().normalize();
        this.parallelism = parallelism;
        if (!List.of("directory", RunState.RELEASE_PULL_REQUEST).contains(releaseMode)) {
            throw new IllegalArgumentException("orchestrator.release.mode must be 'pull-request' or 'directory', not '"
                    + releaseMode + "'");
        }
        this.releaseMode = releaseMode;
        this.baseBranch = baseBranch;
        this.commands = commands;
        this.defaultRepository = defaultRepository == null ? "" : defaultRepository.strip();
        this.repositories = repositories;
    }

    /** Roles that have a model-backed agent, and that agent's name. */
    public static final Map<String, String> LIVE_AGENTS = Map.of(
            "requirements-analyst", "requirements-analyst-llm",
            "architect", "architect-llm",
            "implementer", "implementer-llm");

    public static ScenarioSpec loadScenario(Path file) {
        ScenarioSpec spec = Json.YAML.readValue(file.toFile(), ScenarioSpec.class);
        return spec.withDirectory(file.toAbsolutePath().getParent());
    }

    /** Creates a run: staging workspace from the baseline, baseline snapshot, initial state. */
    public RunState create(Path scenarioFile, ApprovalGateway.Mode mode, Path targetOverride) throws IOException {
        return create(scenarioFile, mode, targetOverride, false);
    }

    public RunState create(Path scenarioFile, ApprovalGateway.Mode mode, Path targetOverride, boolean live)
            throws IOException {
        return create(scenarioFile, mode, targetOverride, live, null, Map.of());
    }

    /** @param models per-role model choices for this run ({@code role -> provider:model}), already validated */
    public RunState create(Path scenarioFile, ApprovalGateway.Mode mode, Path targetOverride, boolean live,
                           Map<String, String> models) throws IOException {
        return create(scenarioFile, mode, targetOverride, live, null, models);
    }

    public RunState createFromPrompt(String prompt, ApprovalGateway.Mode mode, Path targetOverride, Path conventions)
            throws IOException {
        return createFromPrompt(prompt, mode, targetOverride, conventions, Map.of());
    }

    /**
     * A run from a plain-language request: the governed workflow template ({@code workflows/build.yaml}) is
     * filled with the request and written into the run folder as {@code scenario.yaml}, so the run records
     * exactly what it ran. Starts from the target's current code when there is any (a change), from nothing
     * otherwise (a new service). Always live: the agents write the spec, design, plan and code.
     */
    public RunState createFromPrompt(String prompt, ApprovalGateway.Mode mode, Path targetOverride, Path conventions,
                                     Map<String, String> models) throws IOException {
        return createFromPrompt(prompt, mode, targetOverride, conventions, models, null);
    }

    /**
     * @param repository the GitHub repository to build ({@code owner/name}): an existing one is changed, a new
     *                   one is created from the platform template at the first release. Null: the configured
     *                   default repository, or the target folder when one is given.
     */
    public RunState createFromPrompt(String prompt, ApprovalGateway.Mode mode, Path targetOverride, Path conventions,
                                     Map<String, String> models, String repository) throws IOException {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("the request is empty");
        }
        String repo = repository != null && !repository.isBlank() ? Repositories.validate(repository)
                : targetOverride == null && RunState.RELEASE_PULL_REQUEST.equals(releaseMode) && !defaultRepository.isBlank()
                ? Repositories.validate(defaultRepository) : null;
        String request = prompt.strip().lines().findFirst().orElse(prompt.strip());
        Path target = repo != null ? repositories.prepare(repo, request)
                : targetOverride == null ? defaultTarget : targetOverride.toAbsolutePath().normalize();
        Path rules = conventions == null ? defaultConventions : conventions.toAbsolutePath().normalize();
        if (!Files.isRegularFile(rules)) {
            throw new IllegalArgumentException("conventions file " + rules + " does not exist (use --conventions=FILE)");
        }
        tools.jackson.databind.node.ObjectNode doc;
        try (var in = OrchestratorService.class.getClassLoader().getResourceAsStream("workflows/build.yaml")) {
            if (in == null) {
                throw new IllegalStateException("workflow template workflows/build.yaml is missing");
            }
            doc = (tools.jackson.databind.node.ObjectNode) Json.YAML.readTree(in);
        }
        String text = prompt.strip();
        String firstLine = text.lines().findFirst().orElse(text);
        doc.put("id", "build");
        doc.put("title", firstLine.length() > 90 ? firstLine.substring(0, 87) + "..." : firstLine);
        doc.put("baseline", Workspace.tree(target).isEmpty() ? "empty" : "target");
        doc.put("conventions", rules.toString());
        doc.put("requirement", text);
        boolean pullRequest = repo != null || RunState.RELEASE_PULL_REQUEST.equals(releaseMode);
        if (!pullRequest) {
            // Released by copying: nothing is merged on GitHub, so there is no merge checkpoint to wait at.
            var stages = (tools.jackson.databind.node.ArrayNode) doc.path("stages");
            for (int i = stages.size() - 1; i >= 0; i--) {
                if ("merge-gate".equals(stages.get(i).path("agent").asString())) {
                    stages.remove(i);
                }
            }
        }
        String runId = "build-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                + "-" + UUID.randomUUID().toString().substring(0, 4);
        Path file = runsDir.resolve(runId).resolve("scenario.yaml");
        Files.createDirectories(file.getParent());
        Files.writeString(file, Json.YAML.writeValueAsString(doc));
        RunState state = create(file, mode, target, true, runId, models);
        if (pullRequest) {
            state.releaseMode = RunState.RELEASE_PULL_REQUEST;
            state.repository = repo;
            RunPaths.saveState(paths(runId), state);
        }
        return state;
    }

    private RunState create(Path scenarioFile, ApprovalGateway.Mode mode, Path targetOverride, boolean live,
                            String fixedRunId, Map<String, String> models) throws IOException {
        ScenarioSpec scenario = loadScenario(scenarioFile);
        scenario.conventionsPath().filter(p -> !Files.isRegularFile(p)).ifPresent(p -> {
            throw new IllegalArgumentException("Scenario names conventions file " + p + ", which does not exist");
        });
        Path target = targetOverride == null ? defaultTarget : targetOverride.toAbsolutePath().normalize();
        String runId = fixedRunId != null ? fixedRunId : scenario.id() + "-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                + "-" + UUID.randomUUID().toString().substring(0, 4);
        RunPaths paths = new RunPaths(runsDir.resolve(runId));
        Workspace ws = new Workspace(paths.workspace(), paths.snapshots());
        switch (scenario.baseline() == null ? "empty" : scenario.baseline()) {
            case "empty" -> { }
            case "target" -> {
                if (Workspace.tree(target).isEmpty()) {
                    throw new IllegalStateException("Scenario starts from the target, but " + target + " is empty");
                }
                Workspace.copyTree(target, paths.workspace());
            }
            default -> throw new IllegalArgumentException("baseline must be 'empty' or 'target'");
        }
        ws.snapshot("baseline");
        RunState state = new RunState();
        state.runId = runId;
        state.scenarioId = scenario.id();
        state.scenarioPath = scenarioFile.toAbsolutePath().normalize().toString();
        state.targetPath = target.toString();
        state.baselineHash = ws.treeHash(); // promotion requires the target to still match this
        state.approvalMode = mode.name();
        state.live = live;
        state.models = new java.util.LinkedHashMap<>(models == null ? Map.of() : models);
        RunPaths.saveState(paths, state);
        new AuditLog(paths.audit()).record(runId, null, "system", "run.created", Map.of("scenario", scenario.id(),
                "target", target.toString(), "baselineTree", state.baselineHash, "approvalMode", mode.name(),
                "live", live, "models", state.models));
        return state;
    }

    public RunState execute(String runId) throws Exception {
        RunPaths paths = paths(runId);
        RunState state = RunPaths.loadState(paths);
        if (state.status == RunState.RunStatus.COMPLETED) {
            return state;
        }
        ScenarioSpec scenario = loadScenario(Path.of(state.scenarioPath));
        if (state.live) {
            scenario = scenario.live(LIVE_AGENTS);
        }
        ExecutorService workers = Executors.newFixedThreadPool(parallelism, Thread.ofPlatform().name("agent-", 0).factory());
        try {
            RunExecution run = new RunExecution(state, scenario, paths, agents, policy,
                    new ApprovalGateway(ApprovalGateway.Mode.valueOf(state.approvalMode), scenario, paths.root()),
                    maven, workers, settings(paths, state),
                    state.releasesByPullRequest() ? new PullRequestPromoter(commands, baseBranch, paths.scratch(), repositories)
                            : new Promoting.DirectoryPromoter());
            run.run();
            JsonNode metrics = MetricsCalculator.compute(AuditLog.read(paths.audit()), state.activeMillis);
            ReportWriter.write(paths, state, scenario, run.graph(), metrics);
            try {
                Workspace.deleteTree(paths.scratch());
            } catch (java.io.UncheckedIOException e) {
                // a cancelled build may still hold a file handle; scratch is disposable
            }
            return state;
        } finally {
            workers.shutdownNow();
        }
    }

    /** What agents may read beyond their inputs: the baseline snapshot and the run's model choices. */
    private static Map<String, String> settings(RunPaths paths, RunState state) {
        Map<String, String> settings = new java.util.LinkedHashMap<>();
        settings.put("baselineDir", paths.snapshots().resolve("baseline").toString());
        (state.models == null ? Map.<String, String>of() : state.models)
                .forEach((role, model) -> settings.put(ModelRouter.SETTING_PREFIX + role, model));
        if (state.promotion != null) { // a resumed run waiting at the merge checkpoint
            state.promotion.forEach((k, v) -> settings.put(MergeGate.PROMOTION + k, String.valueOf(v)));
        }
        return settings;
    }

    /**
     * Clears the kill switch and continues the run (an explicit, audited human decision). A FAILED run is
     * recovered: its failed and skipped stages return to pending with fresh attempts, and everything that
     * succeeded (approved spec, design, plan, finished tasks) is kept, so fixing the cause (credit, a bug,
     * a decision) does not mean paying for the whole run again.
     */
    public RunState resume(String runId, String who) throws Exception {
        RunPaths paths = paths(runId);
        if (Files.deleteIfExists(paths.stopFile())) {
            new AuditLog(paths.audit()).record(runId, null, "human:" + who, "killswitch.cleared", Map.of());
        }
        RunState state = RunPaths.loadState(paths);
        if (state.status == RunState.RunStatus.FAILED) {
            List<String> reopened = new ArrayList<>();
            state.stages.values().forEach(st -> {
                if (st.status == RunState.StageStatus.FAILED || st.status == RunState.StageStatus.SKIPPED) {
                    st.status = RunState.StageStatus.PENDING;
                    st.attempts = 0;
                    st.pending = null;
                    state.recoveryCycles.remove(st.id);
                    reopened.add(st.id);
                }
            });
            String previous = state.statusReason;
            state.status = RunState.RunStatus.SAFE_STOPPED;
            state.statusReason = null;
            state.endedAt = null;
            RunPaths.saveState(paths, state);
            new AuditLog(paths.audit()).record(runId, null, "human:" + who, "run.recovered",
                    Map.of("stages", reopened, "previousFailure", String.valueOf(previous)));
        }
        return execute(runId);
    }

    public Path approve(String runId, String stage, ApprovalDecision decision) {
        RunPaths paths = paths(runId);
        RunState state = RunPaths.loadState(paths);
        var st = state.stages.get(stage);
        if (st == null || st.status != RunState.StageStatus.AWAITING_APPROVAL) {
            throw new IllegalStateException("Stage '" + stage + "' of run " + runId + " is not awaiting approval");
        }
        return ApprovalGateway.submit(paths.root(), stage, decision);
    }

    public void stop(String runId, String who, String reason) throws IOException {
        RunPaths paths = paths(runId);
        Files.writeString(paths.stopFile(), "stopped by " + who + ": " + reason);
        new AuditLog(paths.audit()).record(runId, null, "human:" + who, "killswitch.engaged", Map.of("reason", reason));
    }

    /**
     * Changes the models of a run that is under way: {@code role -> provider:model}, an empty value returning
     * the role to the default. {@code changes} must already be checked against the roles and allowed providers.
     * Applies to every stage started afterwards (a running stage keeps its model); recorded in the audit log
     * when the run picks it up.
     *
     * @return every change waiting for the run, this one included
     */
    public Map<String, String> changeModels(String runId, String who, Map<String, String> changes) {
        RunPaths paths = paths(runId);
        RunState state = RunPaths.loadState(paths);
        if (state.status == RunState.RunStatus.COMPLETED) {
            throw new IllegalStateException("run " + runId + " is completed: there is nothing left for a model to do");
        }
        if (!state.live) {
            throw new IllegalStateException("run " + runId + " replays recorded output: it uses no model");
        }
        if (changes.isEmpty()) {
            throw new IllegalArgumentException("no model change given");
        }
        Map<String, String> waiting = ModelChanges.request(paths, who, changes);
        new AuditLog(paths.audit()).record(runId, null, "human:" + who, "models.change_requested",
                Map.of("changes", changes, "status", state.status.name()));
        return waiting;
    }

    /** Model changes asked for but not yet picked up by the run. */
    public Map<String, String> pendingModelChanges(String runId) {
        return ModelChanges.pending(paths(runId));
    }

    public RunState status(String runId) {
        return RunPaths.loadState(paths(runId));
    }

    /**
     * The run's dependency graph as it stands: the workflow's stages plus the stages and edges re-planning added
     * (task stages from the plan, a clarification step), rebuilt from the saved state the way the engine does.
     */
    public com.acme.orchestrator.engine.WorkflowGraph graph(String runId) {
        RunState state = status(runId);
        if (state.scenarioPath == null || !Files.exists(Path.of(state.scenarioPath))) {
            throw new IllegalArgumentException("run " + runId + " has no workflow file");
        }
        return RunExecution.buildGraph(loadScenario(Path.of(state.scenarioPath)), state);
    }

    public java.util.Optional<String> verifyAudit(String runId) {
        return AuditLog.verify(paths(runId).audit());
    }

    public List<RunState> list() throws IOException {
        if (!Files.isDirectory(runsDir)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(runsDir)) {
            List<RunState> out = new ArrayList<>();
            for (Path d : dirs.sorted().toList()) {
                if (Files.exists(d.resolve("state.json"))) {
                    out.add(RunPaths.loadState(new RunPaths(d)));
                }
            }
            return out;
        }
    }

    public ObjectNode aggregateMetrics() throws IOException {
        List<JsonNode> perRun = new ArrayList<>();
        for (RunState s : list()) {
            Path m = paths(s.runId).metrics();
            if (Files.exists(m)) {
                perRun.add(Json.MAPPER.readTree(m.toFile()));
            }
        }
        return MetricsCalculator.aggregate(perRun);
    }

    public RunPaths paths(String runId) {
        if (!runId.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("invalid run id");
        }
        RunPaths p = new RunPaths(runsDir.resolve(runId));
        if (!Files.exists(p.state())) {
            throw new IllegalArgumentException("No run " + runId + " in " + runsDir);
        }
        return p;
    }
}
