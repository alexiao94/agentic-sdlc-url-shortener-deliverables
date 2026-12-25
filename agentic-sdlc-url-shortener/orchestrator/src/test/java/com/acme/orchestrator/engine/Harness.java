package com.acme.orchestrator.engine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.agents.Promoting;
import com.acme.orchestrator.governance.ApprovalGateway;
import com.acme.orchestrator.governance.AuditLog;
import com.acme.orchestrator.governance.PolicyEngine;
import com.acme.orchestrator.model.ApprovalDecision;
import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.model.ScenarioSpec;
import com.acme.orchestrator.model.StageSpec;
import com.acme.orchestrator.support.Json;
import com.acme.orchestrator.support.MavenRunner;
import tools.jackson.databind.JsonNode;

/** Builds runs with fake, instantaneous agents so engine behaviour can be tested without Maven. */
final class Harness {

    final Path root;
    final Path target;
    final Map<String, Agent> agents = new HashMap<>();
    final List<String> executionLog = Collections.synchronizedList(new ArrayList<>());
    RunPaths paths;
    RunState state;
    ScenarioSpec scenario;

    Harness(Path root) throws Exception {
        this.root = root;
        this.target = root.resolve("target-dir");
        Files.createDirectories(target);
    }

    static StageSpec stage(String id, String agent, List<String> deps) {
        return new StageSpec(id, agent, null, deps, null, null, null, null, null, null, null);
    }

    static StageSpec stage(String id, String agent, List<String> deps, List<String> exitGates,
                           StageSpec.ApprovalPolicy approval, StageSpec.FailurePolicy onFailure, String fallback,
                           Integer maxAttempts) {
        return new StageSpec(id, agent, fallback, deps, null, exitGates, approval, null, maxAttempts, 5, onFailure);
    }

    Harness scenario(List<StageSpec> stages, Map<String, List<ApprovalDecision>> decisions, Integer budget) {
        Map<String, List<String>> scopes = Map.of("writer", List.of("src/**"), "promoter", List.of("src/**"));
        scenario = new ScenarioSpec("test", "test", "Test scenario", "Do the thing.", "empty", null,
                new ScenarioSpec.Autonomy(budget, 60, 1, scopes, 1000), stages,
                new ScenarioSpec.Approvals(decisions), Json.object(), root);
        return this;
    }

    /** Agent that records its execution and returns one artifact computed from the context. */
    Harness agent(String name, java.util.function.Function<AgentContext, AgentResult> body) {
        agents.put(name, new Agent() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public AgentResult execute(AgentContext ctx) {
                executionLog.add(ctx.stage() + "#" + ctx.execution());
                return body.apply(ctx);
            }
        });
        return this;
    }

    Harness promotingAgent(String name) {
        class P implements Agent, Promoting {
            @Override
            public String name() {
                return name;
            }

            @Override
            public AgentResult execute(AgentContext ctx) {
                executionLog.add(ctx.stage() + "#" + ctx.execution());
                return new AgentResult().artifact("release", Json.object().put("ok", true));
            }
        }
        agents.put(name, new P());
        return this;
    }

    static AgentResult artifact(String key, JsonNode value) {
        return new AgentResult().artifact(key, value);
    }

    static AgentResult file(String path, String content) {
        return new AgentResult().changes(new ChangeSet(List.of(new ChangeSet.FileChange(path, null, content))))
                .artifact("written", Json.object().put("path", path));
    }

    static java.util.function.Function<AgentContext, AgentResult> failTimes(int n, AtomicInteger counter,
                                                                           java.util.function.Function<AgentContext, AgentResult> then) {
        return ctx -> {
            if (counter.incrementAndGet() <= n) {
                throw new IllegalStateException("simulated failure " + counter.get());
            }
            return then.apply(ctx);
        };
    }

    RunState start(ApprovalGateway.Mode mode) throws Exception {
        String runId = "run-" + System.nanoTime();
        paths = new RunPaths(root.resolve("runs").resolve(runId));
        Workspace ws = new Workspace(paths.workspace(), paths.snapshots());
        ws.snapshot("baseline");
        state = new RunState();
        state.runId = runId;
        state.scenarioId = scenario.id();
        state.targetPath = target.toString();
        state.baselineHash = ws.treeHash();
        state.approvalMode = mode.name();
        RunPaths.saveState(paths, state);
        return execute();
    }

    RunState execute() throws Exception {
        state = RunPaths.loadState(paths);
        ExecutorService workers = Executors.newFixedThreadPool(4);
        try {
            new RunExecution(state, scenario, paths, agents, new PolicyEngine(),
                    new ApprovalGateway(ApprovalGateway.Mode.valueOf(state.approvalMode), scenario, paths.root()),
                    new MavenRunner("", false), workers, Map.of("baselineDir", paths.snapshots().resolve("baseline").toString()),
                    new Promoting.DirectoryPromoter()).run();
            return state;
        } finally {
            workers.shutdownNow();
        }
    }

    List<JsonNode> audit() {
        return AuditLog.read(paths.audit());
    }

    long count(String action) {
        return audit().stream().filter(e -> e.path("action").asString().equals(action)).count();
    }

    List<String> actions(String stage) {
        return audit().stream().filter(e -> stage.equals(e.path("stage").asString(null)))
                .map(e -> e.path("action").asString()).toList();
    }
}
