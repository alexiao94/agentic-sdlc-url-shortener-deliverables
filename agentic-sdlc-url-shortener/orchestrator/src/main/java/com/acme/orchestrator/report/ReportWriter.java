package com.acme.orchestrator.report;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.acme.orchestrator.engine.ContextStore;
import com.acme.orchestrator.engine.RunPaths;
import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.engine.WorkflowGraph;
import com.acme.orchestrator.governance.AuditLog;
import com.acme.orchestrator.model.Artifact;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.model.ScenarioSpec;
import com.acme.orchestrator.support.Json;
import tools.jackson.databind.JsonNode;

/**
 * Writes the reviewable outcome of a run: {@code REPORT.md} (engineering
 * summary with evidence), {@code changes.patch} and {@code metrics.json}.
 */
public final class ReportWriter {

    private static final Set<String> TIMELINE = Set.of("run.started", "run.resumed", "stage.started", "stage.cancelled",
            "stage.timeout", "killswitch.engaged", "killswitch.cleared",
            "stage.attempt_failed", "retry.scheduled", "fallback.activated", "change.blocked", "workspace.rolled_back",
            "gate.exit_failed", "gate.entry_failed", "approval.requested", "approval.approve", "approval.reject",
            "approval.amend", "replan.stale", "replan.reopened", "replan.inserted", "replan.amended", "stage.succeeded",
            "stage.recovered", "stage.failed", "release.promoted", "release.promotion_refused", "run.safe_stop",
            "run.completed", "run.failed", "run.paused_for_approval", "run.safe_stopped");

    private ReportWriter() {
    }

    public static void write(RunPaths paths, RunState state, ScenarioSpec scenario, WorkflowGraph graph,
                             JsonNode metrics) throws IOException {
        ContextStore ctx = ContextStore.open(paths.context());
        List<JsonNode> events = AuditLog.read(paths.audit());
        Workspace.DiffSummary diff = Workspace.diff(Workspace.tree(paths.snapshots().resolve("baseline")),
                Workspace.tree(paths.workspace()));
        Files.writeString(paths.patch(), diff.patch());
        Json.MAPPER.writeValue(paths.metrics().toFile(), Json.object().put("runId", state.runId)
                .put("scenario", scenario.id()).put("status", state.status.name()).set("metrics", metrics));

        StringBuilder r = new StringBuilder();
        r.append("# Engineering report: ").append(scenario.title()).append("\n\n");
        r.append("| | |\n|---|---|\n")
                .append("| Run | `").append(state.runId).append("` |\n")
                .append("| Scenario | ").append(scenario.id()).append(" (").append(scenario.type()).append(") |\n")
                .append("| Outcome | **").append(state.status).append("**")
                .append(state.statusReason == null ? "" : " - " + state.statusReason).append(" |\n")
                .append("| Target | `").append(state.targetPath).append("` |\n")
                .append("| Stage executions | ").append(state.stageExecutions).append(" |\n")
                .append("| Audit chain | ").append(AuditLog.verify(paths.audit()).map(e -> "BROKEN: " + e)
                        .orElse("verified (" + events.size() + " events)")).append(" |\n\n");

        r.append("## 1. Requirement and interpretation\n\n> ")
                .append(scenario.requirement().strip().replace("\n", "\n> ")).append("\n\n");
        ctx.value("spec").ifPresent(spec -> {
            r.append("Ambiguity score: ").append(spec.path("ambiguityScore").asDouble()).append(". ");
            if (!spec.path("ambiguity").isEmpty()) {
                r.append("Vague terms found: ");
                spec.path("ambiguity").forEach(i -> r.append("*").append(i.path("term").asString()).append("* (")
                        .append(i.path("problem").asString()).append("); "));
            }
            r.append("\n\n");
            if (!spec.path("clarificationAnswers").isEmpty()) {
                r.append("Clarifications answered by a human: `").append(Json.canonical(spec.path("clarificationAnswers")))
                        .append("`\n\n");
            }
            r.append("| ID | Type | Requirement | Acceptance criteria |\n|---|---|---|---|\n");
            spec.path("requirements").forEach(req -> r.append("| ").append(req.path("id").asString()).append(" | ")
                    .append(req.path("type").asString()).append(" | ").append(cell(req.path("statement").asString()))
                    .append(" | ").append(cell(String.join("<br>", req.path("acceptance").valueStream()
                            .map(JsonNode::asString).toList()))).append(" |\n"));
            list(r, "Non-functional requirements", spec.path("nonFunctional"), n -> n.path("id").asString() + ": "
                    + n.path("statement").asString() + " (target: " + n.path("target").asString() + ")");
            list(r, "Assumptions", spec.path("assumptions"), JsonNode::asString);
            list(r, "Out of scope", spec.path("outOfScope"), JsonNode::asString);
        });

        r.append("## 2. Plan: dependency graph and execution\n\n```mermaid\n").append(graph.toMermaid(
                state.stages.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,
                        e -> e.getValue().status.name())))).append("```\n\n");
        r.append("Hexagons are human checkpoints. Dotted edges are non-linear recovery paths.\n\n");
        r.append("| Stage | Agent | Depends on | Status | Executions | Fallback used |\n|---|---|---|---|---|---|\n");
        for (String id : graph.topologicalOrder()) {
            var spec = graph.stage(id);
            var st = state.stages.get(id);
            r.append("| ").append(id).append(" | ").append(spec.agent()).append(" | ")
                    .append(String.join(", ", spec.dependsOn())).append(" | ").append(st.status).append(" | ")
                    .append(st.executions).append(" | ").append(st.usedFallback ? "yes" : "no").append(" |\n");
        }

        r.append("\n## 3. Timeline\n\n| # | Time | Stage | Actor | Event | Detail |\n|---|---|---|---|---|---|\n");
        for (JsonNode e : events) {
            if (TIMELINE.contains(e.path("action").asString())) {
                r.append("| ").append(e.path("seq").asLong()).append(" | ").append(e.path("ts").asString(), 11, 19)
                        .append(" | ").append(e.path("stage").asString("")).append(" | ").append(e.path("actor").asString())
                        .append(" | ").append(e.path("action").asString()).append(" | ")
                        .append(cell(brief(e.path("details")))).append(" |\n");
            }
        }

        r.append("\n## 4. Decisions (with alternatives considered)\n\n");
        events.stream().filter(e -> e.path("action").asString().equals("decision.recorded")).forEach(e -> {
            JsonNode d = e.path("details");
            r.append("- **").append(d.path("topic").asString()).append("**: ").append(d.path("choice").asString())
                    .append(". _").append(d.path("rationale").asString()).append("_");
            if (!d.path("alternatives").isEmpty()) {
                r.append(" Rejected: ").append(String.join("; ", d.path("alternatives").valueStream().map(JsonNode::asString).toList()));
            }
            r.append(" (").append(e.path("actor").asString()).append(", ").append(e.path("stage").asString()).append(")\n");
        });

        r.append("\n## 5. Human oversight\n\n| Stage | Who | Decision | Comment | Why a human was needed |\n|---|---|---|---|---|\n");
        events.stream().filter(e -> e.path("action").asString().startsWith("approval.")
                && !e.path("action").asString().equals("approval.requested")).forEach(e -> r.append("| ")
                .append(e.path("stage").asString()).append(" | ").append(e.path("actor").asString().replace("human:", ""))
                .append(" | ").append(e.path("details").path("decision").asString()).append(" | ")
                .append(cell(e.path("details").path("comment").asString() + (e.path("details").has("amendment")
                        ? " Amendment: " + e.path("details").path("amendment").asString() : "")))
                .append(" | ").append(cell(String.join("; ", e.path("details").path("reasons").valueStream()
                        .map(JsonNode::asString).toList()))).append(" |\n"));

        r.append("\n## 6. Governance: policy findings and control actions\n\n");
        events.stream().filter(e -> Set.of("policy.evaluated", "change.blocked", "run.safe_stop", "workspace.rolled_back",
                "release.promotion_refused").contains(e.path("action").asString())).forEach(e -> r.append("- `")
                .append(e.path("action").asString()).append("` ").append(e.path("stage").asString("")).append(": ")
                .append(brief(e.path("details"))).append('\n'));

        ctx.value("impact").ifPresent(impact -> {
            r.append("\n## 7. Codebase impact analysis\n\n").append(impact.path("rationale").asString()).append("\n\n");
            r.append("| Class | Layer | Why |\n|---|---|---|\n");
            impact.path("impacted").forEach(i -> r.append("| ").append(i.path("class").asString()).append(" | ")
                    .append(i.path("layer").asString()).append(" | ").append(i.path("reason").asString()).append(" |\n"));
            list(r, "Data flows", impact.path("dataFlow"), JsonNode::asString);
            r.append("Endpoints: ").append(impact.path("endpoints")).append(". Tables: ").append(impact.path("tables"))
                    .append(". Tests to re-run: ").append(impact.path("testsToRerun")).append("\n");
        });

        r.append("\n## 8. Validation evidence\n\n");
        ctx.value("testReport").ifPresent(t -> {
            r.append("Tests: **").append(t.path("passed").asInt()).append("/").append(t.path("total").asInt())
                    .append(" passed**, ").append(t.path("failures").asInt() + t.path("errors").asInt()).append(" failed.\n\n")
                    .append("| Requirement | Verified | Tests |\n|---|---|---|\n");
            t.path("acceptance").forEach(a -> r.append("| ").append(a.path("requirement").asString()).append(" | ")
                    .append(a.path("verified").asBoolean() ? "yes" : "**no**").append(" | ")
                    .append(cell(String.join(", ", a.path("tests").valueStream().map(JsonNode::asString).toList())))
                    .append(" |\n"));
        });
        ctx.value("securityReport").ifPresent(s -> {
            r.append("\nSecurity and compliance review: ").append(s.path("filesScanned").asInt()).append(" files, ")
                    .append(s.path("blocking").asInt()).append(" blocking finding(s).\n");
            s.path("findings").forEach(f -> r.append("- ").append(f.asString()).append('\n'));
        });
        ctx.value("releaseReadiness").ifPresent(rr -> {
            r.append("\n| Readiness check | Result | Detail |\n|---|---|---|\n");
            rr.path("checks").forEach(c -> r.append("| ").append(c.path("name").asString()).append(" | ")
                    .append(c.path("passed").asBoolean() ? "pass" : "**FAIL**").append(" | ")
                    .append(cell(c.path("detail").asString())).append(" |\n"));
            r.append("\nRollback plan: ").append(rr.path("rollbackPlan").asString()).append("\n");
        });

        ctx.value("design").ifPresent(d -> {
            r.append("\n## 9. Risks and trade-offs\n\n| Risk | Likelihood | Impact | Mitigation |\n|---|---|---|---|\n");
            d.path("risks").forEach(k -> r.append("| ").append(cell(k.path("risk").asString())).append(" | ")
                    .append(k.path("likelihood").asString()).append(" | ").append(k.path("impact").asString()).append(" | ")
                    .append(cell(k.path("mitigation").asString())).append(" |\n"));
        });

        r.append("\n## 10. Change set\n\n").append(diff.filesChanged()).append(" file(s), +").append(diff.linesAdded())
                .append(" / -").append(diff.linesRemoved()).append(" lines. Full diff: `changes.patch`.\n\n");
        diff.added().forEach(p -> r.append("- A `").append(p).append("`\n"));
        diff.modified().forEach(p -> r.append("- M `").append(p).append("`\n"));
        diff.deleted().forEach(p -> r.append("- D `").append(p).append("`\n"));

        r.append("\n## 11. Reliability metrics\n\n| Metric | Value |\n|---|---|\n");
        metrics.propertyNames().forEach(k -> {
            if (!k.equals("stageMillis")) {
                r.append("| ").append(k).append(" | ").append(metrics.get(k).asString()).append(" |\n");
            }
        });

        r.append("\n## 12. Lineage (artifact versions and what they were derived from)\n\n")
                .append("| Artifact | v | Producer | Hash | Derived from |\n|---|---|---|---|---|\n");
        ctx.all().forEach((key, versions) -> {
            for (Artifact a : versions) {
                r.append("| ").append(key).append(" | ").append(a.version()).append(" | ").append(a.producer())
                        .append(" | `").append(Json.shortHash(a.hash())).append("` | ")
                        .append(cell(a.derivedFrom().entrySet().stream().map(e -> e.getKey() + "@" + Json.shortHash(e.getValue()))
                                .reduce((x, y) -> x + ", " + y).orElse("-"))).append(" |\n");
            }
        });
        Files.writeString(paths.report(), r.toString());
    }

    private static void list(StringBuilder r, String title, JsonNode items, java.util.function.Function<JsonNode, String> f) {
        if (items == null || items.isEmpty() || items.isMissingNode()) {
            return;
        }
        r.append("\n**").append(title).append("**\n\n");
        items.forEach(i -> r.append("- ").append(f.apply(i)).append('\n'));
        r.append('\n');
    }

    private static String brief(JsonNode details) {
        String s = Json.COMPACT.writeValueAsString(details);
        return s.length() > 220 ? s.substring(0, 217) + "..." : s;
    }

    private static String cell(String s) {
        return s == null ? "" : s.replace("|", "\\|").replace("\n", " ");
    }
}
