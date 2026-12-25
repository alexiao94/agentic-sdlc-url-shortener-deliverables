package com.acme.orchestrator.engine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.agents.Promoting;
import com.acme.orchestrator.governance.ApprovalGateway;
import com.acme.orchestrator.governance.AuditLog;
import com.acme.orchestrator.governance.PolicyEngine;
import com.acme.orchestrator.model.ApprovalDecision;
import com.acme.orchestrator.model.Artifact;
import com.acme.orchestrator.model.Finding;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.model.RunState.RunStatus;
import com.acme.orchestrator.model.RunState.StageState;
import com.acme.orchestrator.model.RunState.StageStatus;
import com.acme.orchestrator.model.ScenarioSpec;
import com.acme.orchestrator.model.StageSpec;
import com.acme.orchestrator.support.Json;
import com.acme.orchestrator.support.MavenRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * The coordinator for one run.
 *
 * <p>Concurrency model: a single coordinator thread owns all state; agents
 * run in parallel on worker threads and only return results. Every state
 * transition, ChangeSet application, approval and re-plan therefore happens
 * on one thread, in a defined order, and is persisted and audited before the
 * next one. Agents are the only parallel part, and they are side-effect free.
 */
public final class RunExecution {

    private static final Logger log = LoggerFactory.getLogger(RunExecution.class);
    static final String WORKSPACE_KEY = "workspace";

    private final RunState state;
    private final ScenarioSpec scenario;
    private final WorkflowGraph graph;
    private final RunPaths paths;
    private final Map<String, Agent> agents;
    private final PolicyEngine policy;
    private final ApprovalGateway approvals;
    private final AuditLog audit;
    private final ContextStore context;
    private final Workspace workspace;
    private final GateEvaluator gates;
    private final ExecutorService workers;
    private final Map<String, String> settings;
    private final Promoting.Promoter promoter;

    private final Map<String, Running> running = new HashMap<>();
    private final ExecutorCompletionService<Completion> completions;
    private String stopReason;
    private RunStatus stopStatus;

    record Completion(String stage, int execution, AgentResult result, Throwable error) {
    }

    private record Running(Future<Completion> future, int execution, Instant deadline, Map<String, String> inputs,
                           String agent) {
    }

    public RunExecution(RunState state, ScenarioSpec scenario, RunPaths paths, Map<String, Agent> agents,
                        PolicyEngine policy, ApprovalGateway approvals, MavenRunner maven, ExecutorService workers,
                        Map<String, String> settings, Promoting.Promoter promoter) {
        this.state = state;
        this.scenario = scenario;
        this.paths = paths;
        this.agents = agents;
        this.policy = policy;
        this.approvals = approvals;
        this.workers = workers;
        this.settings = new LinkedHashMap<>(settings); // promotion adds to it mid-run
        this.promoter = promoter;
        this.audit = new AuditLog(paths.audit());
        this.context = ContextStore.open(paths.context());
        this.workspace = new Workspace(paths.workspace(), paths.snapshots());
        this.gates = new GateEvaluator(context, workspace, maven, paths.scratch());
        this.completions = new ExecutorCompletionService<>(workers);
        this.graph = buildGraph(scenario, state);
        for (StageSpec s : graph.stages()) {
            state.stages.computeIfAbsent(s.id(), StageState::new);
        }
    }

    /** Rebuilds the graph exactly as it was, including stages and edges added by re-planning. */
    public static WorkflowGraph buildGraph(ScenarioSpec scenario, RunState state) {
        WorkflowGraph g = new WorkflowGraph(scenario.stages());
        for (StageSpec inserted : state.insertedStages) {
            if (!g.contains(inserted.id())) {
                g.insertBefore(state.addedDependencies.entrySet().stream()
                        .filter(e -> e.getValue().contains(inserted.id())).map(Map.Entry::getKey).findFirst()
                        .orElseThrow(), inserted);
            }
        }
        state.addedDependencies.forEach((stage, deps) -> deps.forEach(d -> g.addDependency(stage, d)));
        return g;
    }

    public WorkflowGraph graph() {
        return graph;
    }

    public ContextStore context() {
        return context;
    }

    // =====================================================================================
    // Main loop
    // =====================================================================================

    public RunState run() throws Exception {
        boolean resumed = state.status != RunStatus.CREATED;
        Instant segmentStart = Instant.now();
        if (state.startedAt == null) {
            state.startedAt = segmentStart;
        }
        state.status = RunStatus.RUNNING;
        state.statusReason = null;
        state.stages.values().stream().filter(s -> s.status == StageStatus.RUNNING)
                .forEach(s -> s.status = StageStatus.PENDING); // crashed mid-stage: re-run it
        audit("system", resumed ? "run.resumed" : "run.started", null,
                Map.of("scenario", scenario.id(), "graph", graph.topologicalOrder()));
        persist();
        applyModelChanges();
        try {
            loop(segmentStart);
        } catch (Exception e) {
            // Coordinator defect or infrastructure failure: never leave a run half-applied and
            // unexplained. Stop, record why, keep everything needed to inspect and resume.
            log.error("[{}] coordinator error", state.runId, e);
            running.values().forEach(r -> r.future().cancel(true));
            running.keySet().forEach(id -> state.stages.get(id).status = StageStatus.PENDING);
            running.clear();
            state.status = RunStatus.SAFE_STOPPED;
            state.statusReason = "coordinator error: " + e;
            audit("system", "run.safe_stop", null, Map.of("reason", state.statusReason));
        } finally {
            state.activeMillis += Duration.between(segmentStart, Instant.now()).toMillis();
            persist();
        }
        return state;
    }

    private void loop(Instant segmentStart) throws Exception {
        while (true) {
            checkSafeStopTriggers(segmentStart);
            if (stopReason == null) {
                applyModelChanges();
                resolvePendingApprovals();
                scheduleReadyStages();
            }
            if (running.isEmpty()) {
                finish();
                return;
            }
            Future<Completion> done = completions.poll(500, TimeUnit.MILLISECONDS);
            if (done != null && !done.isCancelled()) { // cancelled = superseded work, already accounted for
                Completion c = done.get();
                Running r = running.get(c.stage());
                if (r != null && r.execution() == c.execution()) {
                    running.remove(c.stage());
                    handleCompletion(c, r);
                }
            }
            enforceTimeouts();
        }
    }

    private void finish() {
        Map<StageStatus, Long> counts = state.stages.values().stream()
                .collect(Collectors.groupingBy(s -> s.status, Collectors.counting()));
        if (stopReason != null) {
            state.status = stopStatus;
            state.statusReason = stopReason;
        } else if (state.stages.values().stream().allMatch(s -> s.status == StageStatus.SUCCEEDED)) {
            state.status = RunStatus.COMPLETED;
        } else if (counts.getOrDefault(StageStatus.AWAITING_APPROVAL, 0L) > 0) {
            state.status = RunStatus.PAUSED_FOR_APPROVAL;
            state.statusReason = "awaiting human decision on " + state.stages.values().stream()
                    .filter(s -> s.status == StageStatus.AWAITING_APPROVAL).map(s -> s.id).toList();
        } else {
            state.status = RunStatus.FAILED;
            state.statusReason = "no runnable stages; failed: " + state.stages.values().stream()
                    .filter(s -> s.status == StageStatus.FAILED).map(s -> s.id).toList();
        }
        if (state.status != RunStatus.PAUSED_FOR_APPROVAL) {
            state.endedAt = Instant.now();
        }
        audit("system", "run." + state.status.name().toLowerCase(), null,
                Map.of("reason", String.valueOf(state.statusReason), "stageStatus", statusMap()));
        persist();
    }

    // =====================================================================================
    // Scheduling
    // =====================================================================================

    /** A stage that keeps colliding with parallel work after being serialized has a real problem: stop retrying. */
    static final int MAX_CONFLICTS = 3;

    private void scheduleReadyStages() throws Exception {
        for (String id : graph.topologicalOrder()) {
            StageState st = state.stages.get(id);
            StageSpec spec = graph.stage(id);
            if (st.status != StageStatus.PENDING || running.containsKey(id)) {
                continue;
            }
            // A stage redone after a conflict runs alone, and nothing starts beside it.
            if (running.keySet().stream().anyMatch(r -> state.stages.get(r).runAlone)
                    || (st.runAlone && !running.isEmpty())) {
                continue;
            }
            // Transitive, not just direct: nothing runs while anything upstream is being re-done.
            boolean depsDone = graph.upstreamOf(id).stream()
                    .allMatch(d -> state.stages.get(d).status == StageStatus.SUCCEEDED);
            if (!depsDone) {
                continue;
            }
            if (state.stageExecutions >= scenario.autonomyOrDefault().stageBudget()) {
                safeStop(RunStatus.SAFE_STOPPED, "stage execution budget exhausted ("
                        + scenario.autonomyOrDefault().stageBudget() + ")");
                return;
            }
            List<String> entryFailures = gates.evaluate(spec.entryGates());
            if (!entryFailures.isEmpty()) {
                audit("system", "gate.entry_failed", id, Map.of("failures", entryFailures));
                terminalFailure(id, "entry gates failed: " + entryFailures);
                continue;
            }
            start(spec, st);
            if (st.runAlone) {
                return;
            }
        }
    }

    private void start(StageSpec spec, StageState st) {
        boolean useFallback = st.usedFallback && spec.fallbackAgent() != null;
        String agentName = useFallback ? spec.fallbackAgent() : spec.agent();
        Agent agent = agents.get(agentName);
        if (agent == null) {
            throw new IllegalStateException("No agent registered as '" + agentName + "'");
        }
        st.attempts++;
        st.executions++;
        state.stageExecutions++;
        st.status = StageStatus.RUNNING;
        st.lastStartedAt = Instant.now();
        Map<String, String> inputs = upstreamInputs(spec);
        Path scratch = paths.scratch().resolve(spec.id() + "-" + st.executions);
        com.acme.orchestrator.agents.ActivityLog activity = com.acme.orchestrator.agents.ActivityLog.at(
                com.acme.orchestrator.agents.ActivityLog.file(paths.activity(), spec.id(), st.executions));
        AgentContext ctx = new AgentContext(state.runId, spec.id(), st.executions, st.attempts, scenario,
                workspace.tree(), context, List.copyOf(st.feedback), scratch, Map.copyOf(settings), activity);
        int execution = st.executions;
        audit("agent:" + agentName, "stage.started", spec.id(), Map.of("attempt", st.attempts, "execution", execution,
                "inputs", inputs, "fallback", useFallback, "feedback", st.feedback));
        log.info("[{}] start {} (agent={}, attempt {}/{})", state.runId, spec.id(), agentName, st.attempts,
                spec.maxAttempts());
        activity.note("start", agentName + " started (attempt " + st.attempts + " of " + spec.maxAttempts()
                + (useFallback ? ", fallback agent" : "") + (st.feedback.isEmpty() ? ""
                : ", with " + st.feedback.size() + " item(s) of feedback to address") + ")");
        Future<Completion> f = completions.submit(() -> {
            try {
                AgentResult result = agent.execute(ctx);
                activity.note("done", "Finished; the coordinator now checks the result against the gates");
                return new Completion(spec.id(), execution, result, null);
            } catch (Throwable t) {
                activity.note("error", "Stopped: " + t.getMessage());
                return new Completion(spec.id(), execution, null, t);
            }
        });
        running.put(spec.id(), new Running(f, execution, Instant.now().plusSeconds(spec.timeoutSeconds()), inputs,
                agentName));
        persist();
    }

    /**
     * Latest hash of every artifact produced by any (transitive) upstream stage, plus the
     * workspace. Recorded as the stage's lineage and used to detect staleness: an agent may
     * read any upstream artifact (the test planner reads the spec two hops up).
     */
    private Map<String, String> upstreamInputs(StageSpec spec) {
        Map<String, String> inputs = new LinkedHashMap<>();
        Set<String> upstream = graph.upstreamOf(spec.id());
        context.all().forEach((key, versions) -> {
            Artifact latest = versions.getLast();
            if (upstream.contains(latest.producer()) && !key.equals(WORKSPACE_KEY)) {
                inputs.put(key, latest.hash());
            }
        });
        context.latest(WORKSPACE_KEY).ifPresent(a -> inputs.put(WORKSPACE_KEY, a.hash()));
        return inputs;
    }

    private void enforceTimeouts() throws Exception {
        for (var entry : List.copyOf(running.entrySet())) {
            if (Instant.now().isAfter(entry.getValue().deadline())) {
                entry.getValue().future().cancel(true);
                running.remove(entry.getKey());
                audit("system", "stage.timeout", entry.getKey(), Map.of());
                attemptFailed(entry.getKey(), "timed out after " + graph.stage(entry.getKey()).timeoutSeconds() + "s");
            }
        }
    }

    // =====================================================================================
    // Completion handling: policy -> apply -> exit gates -> approval -> commit
    // =====================================================================================

    private void handleCompletion(Completion c, Running r) throws Exception {
        String id = c.stage();
        StageSpec spec = graph.stage(id);
        StageState st = state.stages.get(id);
        st.lastEndedAt = Instant.now();
        if (c.error() instanceof com.acme.orchestrator.agents.ProviderUnavailableException p) {
            // Not the work's fault (no credit, bad key, overload): don't use an attempt or fail the stage.
            // Stop safely with the reason; once a person fixes it, resume re-runs this stage from the start.
            audit("agent:" + r.agent(), "provider.unavailable", id, Map.of("reason", String.valueOf(p.getMessage())));
            st.attempts = Math.max(0, st.attempts - 1);
            st.status = StageStatus.PENDING;
            st.lastError = p.getMessage();
            safeStop(RunStatus.SAFE_STOPPED, p.getMessage() + " - fix it (for example add credit) and resume the run");
            persist();
            return;
        }
        if (c.error() != null) {
            audit("agent:" + r.agent(), "stage.agent_error", id, Map.of("error", String.valueOf(c.error())));
            if (c.error() instanceof com.acme.orchestrator.agents.AgentUnavailableException) {
                st.attempts = spec.maxAttempts(); // retrying cannot help: fallback if any, else stop
            }
            attemptFailed(id, "agent error: " + c.error());
            return;
        }
        AgentResult result = c.result();
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("summary", result.summary());
        output.put("artifacts", result.artifacts().keySet());
        output.put("files", result.changes().changes().size());
        if (!result.provenance().isEmpty()) {
            output.put("provenance", result.provenance()); // model and prompt-file hashes behind this output
        }
        audit("agent:" + r.agent(), "stage.output", id, output);
        for (AgentResult.Decision d : result.decisions()) {
            audit("agent:" + r.agent(), "decision.recorded", id, Map.of("topic", d.topic(), "choice", d.choice(),
                    "rationale", d.rationale(), "alternatives", d.alternatives()));
        }

        // 1. Policy guardrails on the proposed change.
        List<Finding> findings = new ArrayList<>(result.findings());
        if (!result.changes().isEmpty()) {
            List<String> scope = scenario.autonomyOrDefault().scopeFor(r.agent());
            List<Finding> policyFindings = policy.evaluate(r.agent(), result.changes(), scope,
                    scenario.autonomyOrDefault().changedLinesLimit());
            findings.addAll(policyFindings);
            if (!policyFindings.isEmpty()) {
                audit("policy", "policy.evaluated", id, Map.of("findings", policyFindings.stream().map(Finding::toString).toList()));
            }
            if (policyFindings.stream().anyMatch(f -> f.severity() == Finding.Severity.CRITICAL)) {
                safeStop(RunStatus.SAFE_STOPPED, "critical policy violation in '" + id + "': " + policyFindings.stream()
                        .filter(f -> f.severity() == Finding.Severity.CRITICAL).map(Finding::toString).toList());
                st.status = StageStatus.FAILED;
                persist();
                return;
            }
            List<Finding> blocking = policyFindings.stream().filter(f -> f.severity() == Finding.Severity.BLOCK).toList();
            if (!blocking.isEmpty()) {
                audit("policy", "change.blocked", id, Map.of("findings", blocking.stream().map(Finding::toString).toList()));
                attemptFailed(id, "change blocked by policy: " + blocking);
                return;
            }
        }

        // 2a. Optimistic concurrency: stages that run in parallel (independent plan tasks) each start from a
        // snapshot. A change whose files moved on since then would overwrite another stage's work, so it is
        // rejected and the stage retries on the current code.
        List<String> conflicts = workspace.conflicts(result.changes());
        if (!conflicts.isEmpty()) {
            audit("system", "change.conflict", id, Map.of("files", conflicts));
            String reason = "change conflict: " + conflicts + " changed in the workspace after this stage started "
                    + "(another stage ran in parallel); redo the work on the current code";
            if (++st.conflicts > MAX_CONFLICTS) {
                attemptFailed(id, reason);
                return;
            }
            // Not the agent's fault: redo it, alone, on the current code, without using an attempt.
            st.attempts = Math.max(0, st.attempts - 1);
            st.runAlone = true;
            st.lastError = reason;
            st.feedback.add(reason);
            st.status = StageStatus.PENDING;
            audit("system", "retry.serialized", id, Map.of("conflicts", st.conflicts, "files", conflicts));
            persist();
            return;
        }

        // 2. Apply to the workspace (reversible: snapshot first).
        String snapshot = null;
        if (!result.changes().isEmpty()) {
            snapshot = workspace.snapshot(id + "-exec" + st.executions);
            st.lastSnapshot = snapshot;
            workspace.apply(result.changes());
            context.put(WORKSPACE_KEY, id, st.executions, r.inputs(), Json.object().put("treeHash", workspace.treeHash())
                    .put("filesChanged", result.changes().changes().size()));
            audit("system", "workspace.changed", id, Map.of("snapshot", snapshot,
                    "files", result.changes().changes().stream().map(f -> f.path()).toList()));
        }

        // 3. Publish artifacts with lineage.
        List<String> hashes = new ArrayList<>();
        for (var e : result.artifacts().entrySet()) {
            Artifact a = context.put(e.getKey(), id, st.executions, r.inputs(), e.getValue());
            hashes.add(e.getKey() + "=" + a.hash());
            audit("agent:" + r.agent(), "artifact.published", id, Map.of("key", a.key(), "version", a.version(),
                    "hash", a.hash(), "derivedFrom", a.derivedFrom()));
        }
        String outputHash = Json.sha256(String.join(",", hashes) + "|" + workspace.treeHash());

        // 4. Exit gates.
        List<String> gateFailures = gates.evaluate(spec.exitGates());
        audit("system", gateFailures.isEmpty() ? "gate.exit_passed" : "gate.exit_failed", id,
                Map.of("gates", spec.exitGates(), "failures", gateFailures));
        if (!gateFailures.isEmpty()) {
            if (snapshot != null) {
                rollback(id, snapshot, "exit gate failed");
            }
            gateFailed(id, gateFailures);
            return;
        }

        // 5. Human checkpoint when policy or stage risk requires it.
        List<String> reasons = new ArrayList<>();
        if (spec.approval() == StageSpec.ApprovalPolicy.ALWAYS) {
            reasons.add("stage requires sign-off");
        }
        if (spec.approval() == StageSpec.ApprovalPolicy.ON_HIGH_IMPACT && spec.risk() == StageSpec.Risk.HIGH) {
            reasons.add("high-risk stage");
        }
        findings.stream().filter(f -> f.severity() == Finding.Severity.APPROVAL).forEach(f -> reasons.add(f.toString()));
        st.consumedInputs = r.inputs();
        if (!reasons.isEmpty()) {
            st.status = StageStatus.AWAITING_APPROVAL;
            st.pending = new RunState.PendingOutput();
            st.pending.snapshot = snapshot;
            st.pending.outputHash = outputHash;
            st.pending.reasons = reasons;
            audit("system", "approval.requested", id, Map.of("reasons", reasons));
            persist();
            askForDecision(id);
            return;
        }
        st.pending = new RunState.PendingOutput();
        st.pending.outputHash = outputHash;
        commit(id);
    }

    private void resolvePendingApprovals() throws Exception {
        for (StageState st : List.copyOf(state.stages.values())) {
            if (st.status == StageStatus.AWAITING_APPROVAL) {
                askForDecision(st.id);
            }
        }
    }

    private void askForDecision(String id) throws Exception {
        StageState st = state.stages.get(id);
        ApprovalGateway.Request request = new ApprovalGateway.Request(state.runId, id,
                "Stage '" + id + "' produced output awaiting review", st.pending.reasons, approvalDetails(id));
        var decision = approvals.request(request, state);
        if (decision.isEmpty()) {
            return; // stays AWAITING_APPROVAL; other branches continue; run pauses if nothing else can run
        }
        ApprovalDecision d = decision.get();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("decision", d.decision());
        details.put("comment", String.valueOf(d.comment()));
        details.put("reasons", st.pending.reasons);
        if (d.amendment() != null) {
            details.put("amendment", d.amendment());
        }
        if (!d.answers().isEmpty()) {
            details.put("answers", d.answers());
        }
        audit("human:" + d.approver(), "approval." + d.decision().name().toLowerCase(), id, details);
        context.put("approval." + id, "human:" + d.approver(), st.executions, Map.of("stage-output", st.pending.outputHash),
                Json.valueToTree(d));
        if (d.decision() != ApprovalDecision.Kind.APPROVE && d.reopen() == null && asksForAnotherStage(id)) {
            sendBackToAuthor(id, d);
            return;
        }
        switch (d.decision()) {
            case APPROVE -> commit(id);
            case REJECT -> {
                if (st.pending.snapshot != null) {
                    rollback(id, st.pending.snapshot, "rejected by reviewer");
                }
                st.pending = null;
                attemptFailed(id, "rejected by " + d.approver() + ": " + d.comment());
            }
            case AMEND -> amend(id, d);
        }
    }

    private JsonNode approvalDetails(String id) {
        var details = Json.object();
        context.all().forEach((key, versions) -> {
            Artifact latest = versions.getLast();
            if (latest.producer().equals(id) && !key.equals(WORKSPACE_KEY)) {
                details.set(key, latest.value());
            }
        });
        if (state.stages.get(id).pending != null && state.stages.get(id).pending.snapshot != null) {
            Workspace.DiffSummary diff = Workspace.diff(Workspace.tree(paths.snapshots().resolve(
                    state.stages.get(id).pending.snapshot)), workspace.tree());
            details.set("diff", Json.object().put("filesChanged", diff.filesChanged())
                    .put("linesAdded", diff.linesAdded()).put("linesRemoved", diff.linesRemoved())
                    .set("added", Json.valueToTree(diff.added())));
        }
        return details;
    }

    private void commit(String id) throws Exception {
        StageState st = state.stages.get(id);
        StageSpec spec = graph.stage(id);
        Agent agent = agents.get(st.usedFallback && spec.fallbackAgent() != null ? spec.fallbackAgent() : spec.agent());
        if (agent instanceof Promoting) {
            try {
                Map<String, Object> promoted = promoter.promote(state, workspace, context);
                state.promotion = new LinkedHashMap<>(promoted);
                promoted.forEach((k, v) -> settings.put("promotion." + k, String.valueOf(v)));
                audit("system", "release.promoted", id, promoted);
                com.acme.orchestrator.agents.ActivityLog.at(com.acme.orchestrator.agents.ActivityLog.file(
                        paths.activity(), id, st.executions)).note("done", promoted.containsKey("url")
                        ? "Opened pull request " + promoted.get("url") + " on branch " + promoted.get("branch")
                        : "Copied the release into " + promoted.get("target"));
            } catch (RuntimeException e) {
                audit("system", "release.promotion_refused", id, Map.of("reason", e.getMessage()));
                st.status = StageStatus.FAILED;
                safeStop(RunStatus.SAFE_STOPPED, "promotion refused by change control: " + e.getMessage());
                persist();
                return;
            }
        }
        String previousOutput = st.outputHash;
        st.outputHash = st.pending == null ? null : st.pending.outputHash;
        st.pending = null;
        st.status = StageStatus.SUCCEEDED;
        st.runAlone = false;
        st.conflicts = 0;
        st.feedback.removeIf(f -> !f.startsWith(AgentContext.AMENDMENT_PREFIX));
        if (st.firstFailureAt != null) {
            long mttr = Duration.between(st.firstFailureAt, Instant.now()).toMillis();
            audit("system", "stage.recovered", id, Map.of("recoveryMillis", mttr));
            st.firstFailureAt = null;
        }
        audit("system", "stage.succeeded", id, Map.of("outputHash", String.valueOf(st.outputHash),
                "changedSinceLastSuccess", previousOutput != null && !previousOutput.equals(st.outputHash)));
        log.info("[{}] {} succeeded", state.runId, id);
        expandPlan(id);
        markStaleDownstream(id);
        persist();
    }

    // =====================================================================================
    // Agent-driven re-planning: the approved plan becomes stages of the graph
    // =====================================================================================

    /** The stage that integrates the planned tasks; plan tasks are inserted in front of it. */
    static final String INTEGRATION_STAGE = "implement";
    static final String TASK_PREFIX = "task-";

    /**
     * When {@code id} has just committed a {@code plan} artifact (after its approval), add one stage per task
     * to the graph, in front of the integration stage, wired by the tasks' dependencies. If an earlier plan
     * was expanded and the tasks changed, its task stages are replaced. Persisted like any re-plan, so a
     * resumed run rebuilds the same graph.
     */
    private void expandPlan(String id) {
        Optional<Artifact> plan = context.latest("plan");
        if (plan.isEmpty() || !plan.get().producer().equals(id) || !graph.contains(INTEGRATION_STAGE)) {
            return;
        }
        List<StageSpec> wanted = taskStages(id, plan.get().value().path("tasks"), graph.stage(INTEGRATION_STAGE));
        List<StageSpec> current = graph.stages().stream().filter(s -> s.id().startsWith(TASK_PREFIX)).toList();
        if (current.equals(wanted)) {
            return;
        }
        for (StageSpec old : current) {
            graph.removeStage(old.id());
            state.stages.remove(old.id());
            state.insertedStages.removeIf(s -> s.id().equals(old.id()));
            state.addedDependencies.values().forEach(deps -> deps.remove(old.id()));
        }
        for (StageSpec task : wanted) {
            graph.insertBefore(INTEGRATION_STAGE, task);
            state.insertedStages.add(task);
            state.addedDependencies.computeIfAbsent(INTEGRATION_STAGE, k -> new ArrayList<>()).add(task.id());
            state.stages.put(task.id(), new StageState(task.id()));
        }
        audit("system", "replan.expanded", id, Map.of("tasks", wanted.stream().map(StageSpec::id).toList(),
                "replaced", current.stream().map(StageSpec::id).toList(), "graph", graph.topologicalOrder()));
        log.info("[{}] plan expanded into {} task stage(s): {}", state.runId, wanted.size(),
                wanted.stream().map(StageSpec::id).toList());
    }

    /**
     * One stage per task, in dependency order (the plan_valid gate guarantees a DAG). A task stage runs the
     * integration stage's agent under the same exit gates, attempt limit and timeout, so the workflow template
     * defines how tasks are governed; it pauses for a human only when policy flags its change.
     */
    static List<StageSpec> taskStages(String planStage, JsonNode tasks, StageSpec integration) {
        Map<String, List<String>> deps = new LinkedHashMap<>();
        tasks.forEach(t -> deps.put(t.path("id").asString(),
                t.path("dependsOn").valueStream().map(JsonNode::asString).toList()));
        List<String> order = new ArrayList<>();
        while (order.size() < deps.size()) {
            int before = order.size();
            deps.forEach((task, ds) -> {
                if (!order.contains(task) && order.containsAll(ds)) {
                    order.add(task);
                }
            });
            if (order.size() == before) {
                throw new IllegalStateException("plan tasks are not a DAG: " + deps);
            }
        }
        List<StageSpec> out = new ArrayList<>();
        for (String task : order) {
            List<String> stageDeps = new ArrayList<>(List.of(planStage));
            deps.get(task).forEach(d -> stageDeps.add(TASK_PREFIX + d));
            // A person reviews the integrated result; a task pauses only for what policy flags (migrations,
            // dependencies off the allowlist, large changes), never for routine sign-off of every step.
            StageSpec.ApprovalPolicy approval = integration.approval() == StageSpec.ApprovalPolicy.NEVER
                    ? StageSpec.ApprovalPolicy.NEVER : StageSpec.ApprovalPolicy.ON_HIGH_IMPACT;
            out.add(new StageSpec(TASK_PREFIX + task, integration.agent(), null, stageDeps, null,
                    integration.exitGates(), approval, StageSpec.Risk.LOW, integration.maxAttempts(),
                    integration.timeoutSeconds(), null));
        }
        return out;
    }

    /** Re-plan on upstream change: any succeeded stage whose consumed inputs are outdated runs again. */
    private void markStaleDownstream(String id) {
        for (String down : graph.downstreamOf(id)) {
            StageState ds = state.stages.get(down);
            Running r = running.get(down);
            if (r != null && r.inputs().entrySet().stream().anyMatch(e -> context.latest(e.getKey())
                    .filter(a -> !a.hash().equals(e.getValue())).isPresent())) {
                cancelIfRunning(down, "superseded: inputs changed by '" + id + "'");
                continue;
            }
            if (ds.status != StageStatus.SUCCEEDED && ds.status != StageStatus.AWAITING_APPROVAL) {
                continue;
            }
            Map<String, String> changed = new LinkedHashMap<>();
            ds.consumedInputs.forEach((key, hash) -> context.latest(key)
                    .filter(a -> !a.hash().equals(hash)).ifPresent(a -> changed.put(key, a.hash())));
            if (!changed.isEmpty()) {
                if (ds.status == StageStatus.AWAITING_APPROVAL && ds.pending != null && ds.pending.snapshot != null) {
                    rollback(down, ds.pending.snapshot, "superseded by upstream change");
                }
                ds.status = StageStatus.PENDING;
                ds.attempts = 0;
                ds.pending = null;
                audit("system", "replan.stale", down, Map.of("trigger", id, "changedInputs", changed.keySet()));
            }
        }
    }

    // =====================================================================================
    // Failure handling: retry -> fallback -> non-linear recovery -> safe stop
    // =====================================================================================

    private void attemptFailed(String id, String reason) throws Exception {
        StageState st = state.stages.get(id);
        StageSpec spec = graph.stage(id);
        st.lastError = reason;
        if (st.firstFailureAt == null) {
            st.firstFailureAt = Instant.now();
        }
        st.feedback.add(reason);
        audit("system", "stage.attempt_failed", id, Map.of("attempt", st.attempts, "reason", reason));
        if (st.attempts < spec.maxAttempts()) {
            long backoff = (long) scenario.autonomyOrDefault().backoffMillis() << Math.min(6, st.attempts - 1);
            audit("system", "retry.scheduled", id, Map.of("nextAttempt", st.attempts + 1, "backoffMillis", backoff));
            Thread.sleep(backoff);
            st.status = StageStatus.PENDING;
        } else if (spec.fallbackAgent() != null && !st.usedFallback && !liveUpstream(id).isEmpty()) {
            // A replay fallback answers the recorded spec and design, not the live ones upstream: its output
            // could only fail the traceability gates. Stop and leave the decision to a human instead.
            List<String> live = liveUpstream(id);
            audit("system", "fallback.refused", id, Map.of("to", spec.fallbackAgent(), "liveUpstream", live));
            terminalFailure(id, "attempts exhausted: " + reason + "; replay fallback refused because " + live
                    + " ran live, so recorded output would not match their artifacts");
        } else if (spec.fallbackAgent() != null && !st.usedFallback) {
            st.usedFallback = true;
            st.attempts = 0;
            st.status = StageStatus.PENDING;
            audit("system", "fallback.activated", id, Map.of("from", spec.agent(), "to", spec.fallbackAgent()));
        } else {
            terminalFailure(id, "attempts exhausted: " + reason);
        }
        persist();
    }

    /** Upstream stages whose current output came from a model-backed agent rather than a replay. */
    private List<String> liveUpstream(String id) {
        return graph.upstreamOf(id).stream()
                .filter(u -> graph.stage(u).agent().endsWith("-llm"))
                .filter(u -> state.stages.get(u).status == StageStatus.SUCCEEDED && !state.stages.get(u).usedFallback)
                .sorted().toList();
    }

    private void gateFailed(String id, List<String> failures) throws Exception {
        StageSpec spec = graph.stage(id);
        StageSpec.FailurePolicy fp = spec.onFailure();
        if (fp == null) {
            attemptFailed(id, "exit gates failed: " + failures);
            return;
        }
        int cycles = state.recoveryCycles.getOrDefault(id, 0);
        if (cycles >= fp.cycles()) {
            terminalFailure(id, "recovery cycles exhausted (" + fp.cycles() + "): " + failures);
            return;
        }
        state.recoveryCycles.put(id, cycles + 1);
        StageState st = state.stages.get(id);
        if (st.firstFailureAt == null) {
            st.firstFailureAt = Instant.now();
        }
        if (fp.reopen() != null) {
            reopen(fp.reopen(), id, "downstream stage '" + id + "' failed: " + failures);
        } else if (fp.insertBefore() != null) {
            StageSpec inserted = fp.insertBefore();
            if (!graph.contains(inserted.id())) {
                graph.insertBefore(id, inserted);
                state.insertedStages.add(inserted);
                state.addedDependencies.computeIfAbsent(id, k -> new ArrayList<>()).add(inserted.id());
                state.stages.put(inserted.id(), new StageState(inserted.id()));
            } else {
                state.stages.get(inserted.id()).status = StageStatus.PENDING;
                state.stages.get(inserted.id()).attempts = 0;
            }
            st.status = StageStatus.PENDING;
            st.attempts = 0;
            // The re-run must know which gates its last output failed, not only what the human answered.
            failures.stream().map(f -> "exit gate failed: " + f).filter(f -> !st.feedback.contains(f))
                    .forEach(st.feedback::add);
            audit("system", "replan.inserted", id, Map.of("inserted", inserted.id(), "agent", inserted.agent(),
                    "reason", failures, "graph", graph.topologicalOrder()));
        }
        persist();
    }

    /** Non-linear control flow: send work back to an upstream stage, invalidating everything after it. */
    private void reopen(String target, String trigger, String feedback) {
        StageState ts = state.stages.get(target);
        if (ts.lastSnapshot != null) {
            rollback(target, ts.lastSnapshot, "reopened by '" + trigger + "'");
        }
        ts.status = StageStatus.PENDING;
        ts.attempts = 0;
        // The rollback undoes the earlier passes, fixes included: carry every earlier finding forward.
        List<String> history = state.reopenFindings.computeIfAbsent(target, k -> new ArrayList<>());
        for (String earlier : history) {
            String carried = "Still required (from an earlier review cycle; keep it fixed): " + earlier;
            if (!earlier.equals(feedback) && !ts.feedback.contains(carried)) {
                ts.feedback.add(carried);
            }
        }
        history.add(feedback);
        ts.feedback.add(feedback);
        for (String down : graph.downstreamOf(target)) {
            StageState ds = state.stages.get(down);
            cancelIfRunning(down, "superseded: upstream '" + target + "' reopened");
            ds.status = StageStatus.PENDING;
            ds.attempts = 0; // a new cycle: earlier attempts were against superseded inputs
            ds.pending = null;
        }
        audit("system", "replan.reopened", target, Map.of("trigger", trigger, "feedback", feedback,
                "invalidated", graph.downstreamOf(target)));
    }

    /** In-flight work on outdated inputs is cancelled; its result would be discarded anyway. */
    private void cancelIfRunning(String id, String why) {
        Running r = running.remove(id);
        if (r != null) {
            r.future().cancel(true);
            state.stages.get(id).status = StageStatus.PENDING;
            state.stages.get(id).attempts = 0; // superseded, not failed: does not consume the retry budget
            audit("system", "stage.cancelled", id, Map.of("reason", why, "execution", r.execution()));
        }
    }

    /** The clarifier only presents questions another stage asked: its own output is not what a reviewer judges. */
    private boolean asksForAnotherStage(String id) {
        return CLARIFIER.equals(graph.stage(id).agent());
    }

    static final String CLARIFIER = "clarifier";

    /**
     * Rejecting or amending clarification questions is feedback for the stage that asked them (the requirements
     * analyst), not for the clarifier, which only presents them: re-running it would ask the same questions
     * again. The checkpoint is committed as decided, and the asking stage re-runs with the reviewer's words:
     * an amendment as a mandatory requirement, a rejection as what was wrong with the questions. A person's
     * decision does not use up the stage's automatic recovery cycles.
     */
    private void sendBackToAuthor(String id, ApprovalDecision d) throws Exception {
        String author = state.addedDependencies.entrySet().stream().filter(e -> e.getValue().contains(id))
                .map(Map.Entry::getKey).findFirst()
                .orElseGet(() -> graph.stages().stream().filter(s -> s.dependsOn().contains(id)).map(StageSpec::id)
                        .findFirst().orElseThrow(() -> new IllegalStateException("no stage asked the questions at " + id)));
        String feedback = d.decision() == ApprovalDecision.Kind.AMEND
                ? AgentContext.AMENDMENT_PREFIX + d.amendment()
                : "The product owner rejected your clarification questions. Ask again, or decide, based on this: "
                + d.comment();
        StageState as = state.stages.get(author);
        if (!as.feedback.contains(feedback)) {
            as.feedback.add(feedback);
        }
        as.status = StageStatus.PENDING;
        as.attempts = 0;
        state.recoveryCycles.computeIfPresent(author, (k, v) -> Math.max(0, v - 1));
        audit("human:" + d.approver(), "replan.redirected", author, Map.of("raisedAt", id,
                "decision", d.decision().name(), "feedback", feedback));
        commit(id);
    }

    private void amend(String id, ApprovalDecision d) {
        StageState st = state.stages.get(id);
        String target = d.reopen() == null ? id : d.reopen();
        if (!target.equals(id) && !graph.contains(target)) {
            throw new IllegalArgumentException("Amendment targets unknown stage " + target);
        }
        if (st.pending != null && st.pending.snapshot != null) {
            rollback(id, st.pending.snapshot, "amended by reviewer");
        }
        st.pending = null;
        StageState ts = state.stages.get(target);
        ts.feedback.add(AgentContext.AMENDMENT_PREFIX + d.amendment());
        ts.status = StageStatus.PENDING;
        ts.attempts = 0;
        if (!target.equals(id)) {
            // Everything between the amended stage and the reviewer's stage is now based on outdated input.
            for (String down : graph.downstreamOf(target)) {
                cancelIfRunning(down, "superseded: amendment to '" + target + "'");
            }
        }
        if (!target.equals(id)) {
            st.status = StageStatus.PENDING;
            st.attempts = 0;
        }
        audit("human:" + d.approver(), "replan.amended", target, Map.of("amendment", String.valueOf(d.amendment()),
                "raisedAt", id));
        // Downstream stages are re-planned by staleness once the amended stage produces new output.
    }

    private void terminalFailure(String id, String reason) {
        StageState st = state.stages.get(id);
        st.status = StageStatus.FAILED;
        st.lastError = reason;
        for (String down : graph.downstreamOf(id)) {
            if (state.stages.get(down).status == StageStatus.PENDING) {
                state.stages.get(down).status = StageStatus.SKIPPED;
            }
        }
        audit("system", "stage.failed", id, Map.of("reason", reason));
        safeStop(RunStatus.FAILED, "stage '" + id + "' failed: " + reason);
    }

    /**
     * A person changed models while the run was under way ({@link ModelChanges}): record it in the run's state
     * and the audit log, and give it to every stage started from now on. Running stages keep their model.
     */
    private void applyModelChanges() {
        if (state.models == null) {
            state.models = new LinkedHashMap<>();
        }
        ModelChanges.Applied applied = ModelChanges.take(paths, state.models);
        if (applied.changes().isEmpty()) {
            return;
        }
        applied.changes().forEach((role, model) -> {
            String key = com.acme.orchestrator.agents.llm.ModelRouter.SETTING_PREFIX + role;
            if (model == null || model.isBlank()) {
                settings.remove(key);
            } else {
                settings.put(key, model);
            }
        });
        audit("human:" + applied.by(), "models.changed", null, Map.of("changes", applied.changes(),
                "models", Map.copyOf(state.models), "running", List.copyOf(running.keySet())));
        log.info("[{}] models changed by {}: {}", state.runId, applied.by(), applied.changes());
        persist();
    }

    private void rollback(String id, String snapshot, String why) {
        workspace.restore(snapshot);
        context.put(WORKSPACE_KEY, "system", 0, Map.of(), Json.object().put("treeHash", workspace.treeHash())
                .put("rolledBackTo", snapshot));
        audit("system", "workspace.rolled_back", id, Map.of("snapshot", snapshot, "reason", why));
    }

    // =====================================================================================
    // Safe stop
    // =====================================================================================

    private void checkSafeStopTriggers(Instant segmentStart) {
        if (stopReason != null) {
            return;
        }
        if (Files.exists(paths.stopFile())) {
            safeStop(RunStatus.SAFE_STOPPED, "kill switch engaged (" + paths.stopFile().getFileName() + ")");
            return;
        }
        long elapsed = state.activeMillis + Duration.between(segmentStart, Instant.now()).toMillis();
        if (elapsed > scenario.autonomyOrDefault().wallClockSeconds() * 1000L) {
            safeStop(RunStatus.SAFE_STOPPED, "wall-clock budget exhausted");
        }
    }

    /** Stops scheduling, lets in-flight agents finish (their output is not committed), persists state. */
    private void safeStop(RunStatus status, String reason) {
        if (stopReason != null) {
            return;
        }
        stopReason = reason;
        stopStatus = status;
        audit("system", "run.safe_stop", null, Map.of("reason", reason, "inFlight", running.keySet()));
        log.warn("[{}] SAFE STOP: {}", state.runId, reason);
        for (Running r : running.values()) {
            r.future().cancel(true);
        }
        running.keySet().forEach(id -> state.stages.get(id).status = StageStatus.PENDING);
        running.clear();
    }

    // =====================================================================================

    private Map<String, String> statusMap() {
        Map<String, String> m = new LinkedHashMap<>();
        state.stages.forEach((k, v) -> m.put(k, v.status.name()));
        return m;
    }

    private void audit(String actor, String action, String stage, Map<String, ?> details) {
        audit.record(state.runId, stage, actor, action, details);
    }

    private void persist() {
        RunPaths.saveState(paths, state);
        try {
            Files.writeString(paths.graph(), graph.toMermaid(statusMap()));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
