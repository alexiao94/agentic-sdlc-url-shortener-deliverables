package com.acme.orchestrator.engine;

import static com.acme.orchestrator.engine.Harness.artifact;
import static com.acme.orchestrator.engine.Harness.failTimes;
import static com.acme.orchestrator.engine.Harness.file;
import static com.acme.orchestrator.engine.Harness.stage;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.acme.orchestrator.governance.ApprovalGateway;
import com.acme.orchestrator.governance.ApprovalGateway.Mode;
import com.acme.orchestrator.governance.AuditLog;
import com.acme.orchestrator.governance.MetricsCalculator;
import com.acme.orchestrator.model.ApprovalDecision;
import com.acme.orchestrator.model.ApprovalDecision.Kind;
import com.acme.orchestrator.model.RunState.RunStatus;
import com.acme.orchestrator.model.RunState.StageStatus;
import com.acme.orchestrator.model.StageSpec;
import com.acme.orchestrator.model.StageSpec.ApprovalPolicy;
import com.acme.orchestrator.model.StageSpec.FailurePolicy;
import com.acme.orchestrator.support.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Behaviour of the coordinator: scheduling, recovery, re-planning, governance and safe stop. */
class RunExecutionTest {

    @TempDir
    java.nio.file.Path tmp;

    private static final ApprovalDecision APPROVE = new ApprovalDecision(Kind.APPROVE, "alice", "ok", null, Map.of());

    private Harness diamond() throws Exception {
        // a -> (b || c) -> d : parallel branches with a synchronisation barrier
        return new Harness(tmp)
                .agent("A", ctx -> artifact("a", Json.object().put("v", 1)))
                .agent("B", ctx -> artifact("b", Json.object().put("v", 2)))
                .agent("C", ctx -> artifact("c", Json.object().put("v", 3)))
                .agent("D", ctx -> artifact("d", Json.object().put("sum",
                        ctx.artifact("b").orElseThrow().path("v").asInt() + ctx.artifact("c").orElseThrow().path("v").asInt())))
                .scenario(List.of(stage("a", "A", List.of()), stage("b", "B", List.of("a")), stage("c", "C", List.of("a")),
                        stage("d", "D", List.of("b", "c"))), Map.of(), null);
    }

    @Test
    void parallelBranchesJoinAtBarrierAndContextFlowsAcrossStages() throws Exception {
        Harness h = diamond();
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        List<String> order = h.executionLog;
        assertThat(order.getFirst()).isEqualTo("a#1");
        assertThat(order.getLast()).isEqualTo("d#1");
        assertThat(order).containsExactlyInAnyOrder("a#1", "b#1", "c#1", "d#1");
        var d = ContextStore.open(h.paths.context()).latest("d").orElseThrow();
        assertThat(d.value().path("sum").asInt()).isEqualTo(5);
        assertThat(d.derivedFrom()).containsKeys("a", "b", "c"); // lineage across all upstream stages
        assertThat(AuditLog.verify(h.paths.audit())).isEmpty();
    }

    @Test
    void transientFailureIsRetriedWithBackoffAndRecoveryIsMeasured() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Harness h = new Harness(tmp).agent("A", failTimes(1, calls, ctx -> artifact("a", Json.object())))
                .scenario(List.of(stage("a", "A", List.of())), Map.of(), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(calls.get()).isEqualTo(2);
        var metrics = MetricsCalculator.compute(h.audit(), h.state.activeMillis);
        assertThat(metrics.path("retries").asInt()).isEqualTo(1);
        assertThat(metrics.path("incidentsRecovered").asInt()).isEqualTo(1);
        assertThat(metrics.path("successRate").asDouble()).isEqualTo(0.5);
    }

    @Test
    void fallbackAgentTakesOverWhenPrimaryExhaustsAttempts() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Harness h = new Harness(tmp)
                .agent("Primary", failTimes(99, calls, ctx -> artifact("a", Json.object())))
                .agent("Fallback", ctx -> artifact("a", Json.object().put("by", "fallback")))
                .scenario(List.of(stage("a", "Primary", List.of(), null, null, null, "Fallback", 2)), Map.of(), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(calls.get()).isEqualTo(2);
        assertThat(h.state.stages.get("a").usedFallback).isTrue();
        assertThat(h.count("fallback.activated")).isEqualTo(1);
    }

    @Test
    void unavailableAgentSkipsRetriesAndFallsBackImmediately() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Harness h = new Harness(tmp)
                .agent("Live", ctx -> {
                    calls.incrementAndGet();
                    throw new com.acme.orchestrator.agents.AgentUnavailableException("no credentials");
                })
                .agent("Offline", ctx -> artifact("a", Json.object()))
                .scenario(List.of(stage("a", "Live", List.of(), null, null, null, "Offline", 3)), Map.of(), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(h.count("retry.scheduled")).isZero();
        assertThat(h.count("fallback.activated")).isEqualTo(1);
    }

    @Test
    void aRefusalIsNotRetriedWithTheSamePromptAndRecordsTheCategory() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Harness h = new Harness(tmp)
                .agent("Live", ctx -> {
                    calls.incrementAndGet();
                    throw new com.acme.orchestrator.agents.ModelRefusedException(
                            Map.of("category", "cyber", "outputTokens", "41000"));
                })
                .agent("Offline", ctx -> artifact("a", Json.object()))
                .scenario(List.of(stage("a", "Live", List.of(), null, null, null, "Offline", 3)), Map.of(), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(calls.get()).isEqualTo(1); // one billed decline, not three
        assertThat(h.count("retry.scheduled")).isZero();
        assertThat(h.audit().stream().filter(e -> e.path("action").asString().equals("stage.agent_error"))
                .map(e -> e.path("details").path("error").asString()).findFirst().orElseThrow())
                .contains("category=cyber", "outputTokens=41000");
    }

    @Test
    void replayFallbackIsRefusedWhenUpstreamStagesRanLive() throws Exception {
        Harness h = new Harness(tmp)
                .agent("analyst-llm", ctx -> artifact("spec", Json.object().put("by", "model")))
                .agent("implementer-llm", ctx -> {
                    throw new com.acme.orchestrator.agents.ModelRefusedException(Map.of("category", "cyber"));
                })
                .agent("implementer", ctx -> artifact("impl", Json.object().put("by", "replay")))
                .scenario(List.of(stage("spec", "analyst-llm", List.of(), null, null, null, null, 1),
                        stage("impl", "implementer-llm", List.of("spec"), null, null, null, "implementer", 3)), Map.of(), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.FAILED);
        assertThat(h.count("fallback.refused")).isEqualTo(1);
        assertThat(h.count("fallback.activated")).isZero();
        assertThat(h.state.stages.get("impl").lastError).contains("replay fallback refused", "[spec] ran live");
    }

    @Test
    void exhaustedStageFailsRunAndSkipsDownstream() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Harness h = new Harness(tmp).agent("A", failTimes(99, calls, ctx -> artifact("a", Json.object())))
                .agent("B", ctx -> artifact("b", Json.object()))
                .scenario(List.of(stage("a", "A", List.of(), null, null, null, null, 2), stage("b", "B", List.of("a"))),
                        Map.of(), null);
        var s = h.start(Mode.SCRIPTED);
        assertThat(s.status).isEqualTo(RunStatus.FAILED);
        assertThat(s.stages.get("a").status).isEqualTo(StageStatus.FAILED);
        assertThat(s.stages.get("b").status).isEqualTo(StageStatus.SKIPPED);
        assertThat(h.executionLog).doesNotContain("b#1");
    }

    @Test
    void downstreamGateFailureReopensUpstreamWithFeedbackAndRollsBackWorkspace() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        Harness h = new Harness(tmp)
                .agent("writer", ctx -> file("src/Impl.java", "version " + ctx.execution() + " feedback=" + ctx.feedback().size()))
                .agent("tester", ctx -> artifact("testReport", Json.object().put("total", 1)
                        .put("failures", checks.incrementAndGet() == 1 ? 1 : 0).put("errors", 0)))
                .scenario(List.of(stage("build", "writer", List.of()),
                        stage("check", "tester", List.of("build"), List.of("tests_passed"), null,
                                new FailurePolicy("build", null, 2), null, null)), Map.of(), null);
        var s = h.start(Mode.SCRIPTED);
        assertThat(s.status).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.executionLog).containsExactly("build#1", "check#1", "build#2", "check#2");
        assertThat(Files.readString(h.paths.workspace().resolve("src/Impl.java"))).isEqualTo("version 2 feedback=1");
        assertThat(h.count("replan.reopened")).isEqualTo(1);
        assertThat(h.count("workspace.rolled_back")).isEqualTo(1);
    }

    @Test
    void reopenCyclesAreBounded() throws Exception {
        Harness h = new Harness(tmp)
                .agent("writer", ctx -> file("src/Impl.java", "v" + ctx.execution()))
                .agent("tester", ctx -> artifact("testReport", Json.object().put("total", 1).put("failures", 1)))
                .scenario(List.of(stage("build", "writer", List.of()),
                        stage("check", "tester", List.of("build"), List.of("tests_passed"), null,
                                new FailurePolicy("build", null, 2), null, null)), Map.of(), null);
        var s = h.start(Mode.SCRIPTED);
        assertThat(s.status).isEqualTo(RunStatus.FAILED);
        assertThat(h.count("replan.reopened")).isEqualTo(2);
        assertThat(s.stages.get("check").lastError).contains("recovery cycles exhausted");
    }

    @Test
    void failedGateInsertsClarificationStageAndResumedRunRebuildsSameGraph() throws Exception {
        StageSpec clarify = new StageSpec("clarification", "clarifier", null, null, null, null, ApprovalPolicy.ALWAYS,
                null, null, 5, null);
        Harness h = new Harness(tmp)
                .agent("analyst", ctx -> artifact("spec", Json.object().set("openQuestions",
                        ctx.artifact("approval.clarification").isPresent() ? Json.array() : Json.array().add("Q1"))))
                .agent("clarifier", ctx -> artifact("questions", Json.object().put("n", 1)))
                .agent("B", ctx -> artifact("b", Json.object()))
                .scenario(List.of(stage("requirements", "analyst", List.of(), List.of("no_open_questions"), null,
                        new FailurePolicy(null, clarify, 1), null, null), stage("build", "B", List.of("requirements"))),
                        Map.of(), null);
        var s = h.start(Mode.INBOX);
        assertThat(s.status).isEqualTo(RunStatus.PAUSED_FOR_APPROVAL);
        assertThat(s.insertedStages).extracting(StageSpec::id).containsExactly("clarification");
        assertThat(s.stages.get("clarification").status).isEqualTo(StageStatus.AWAITING_APPROVAL);

        ApprovalGateway.submit(h.paths.root(), "clarification",
                new ApprovalDecision(Kind.APPROVE, "pm", "answered", null, Map.of("Q1", "A")));
        var resumed = h.execute(); // new RunExecution: graph rebuilt from persisted re-plan
        assertThat(resumed.status).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.executionLog).containsExactly("requirements#1", "clarification#1", "requirements#2", "build#1");
    }

    @Test
    void rejectingOrAmendingClarificationQuestionsSendsTheWordsToTheAgentThatAskedThem() throws Exception {
        StageSpec clarify = new StageSpec("clarification", "clarifier", null, null, null, null, ApprovalPolicy.ALWAYS,
                null, null, 5, null);
        List<List<String>> analystFeedback = new java.util.ArrayList<>();
        Harness h = new Harness(tmp)
                .agent("analyst", ctx -> {
                    analystFeedback.add(List.copyOf(ctx.feedback()));
                    // Asks until it has been told what to build, then writes the spec.
                    boolean told = ctx.feedback().stream().anyMatch(f -> f.contains("registration form"));
                    return artifact("spec", Json.object().set("openQuestions", told ? Json.array() : Json.array().add("Q1")));
                })
                .agent("clarifier", ctx -> artifact("questions", Json.object().put("n", 1)))
                .agent("B", ctx -> artifact("b", Json.object()))
                .scenario(List.of(stage("requirements", "analyst", List.of(), List.of("no_open_questions"), null,
                        new FailurePolicy(null, clarify, 2), null, null), stage("build", "B", List.of("requirements"))),
                        Map.of(), null);
        assertThat(h.start(Mode.INBOX).status).isEqualTo(RunStatus.PAUSED_FOR_APPROVAL);

        // Rejected: the analyst re-runs with the reason, asks again, and the checkpoint comes back.
        ApprovalGateway.submit(h.paths.root(), "clarification",
                new ApprovalDecision(Kind.REJECT, "pm", "these questions miss the point", null, Map.of()));
        var asked = h.execute();
        assertThat(asked.status).isEqualTo(RunStatus.PAUSED_FOR_APPROVAL);
        assertThat(analystFeedback.getLast()).anyMatch(f -> f.contains("rejected your clarification questions")
                && f.contains("these questions miss the point"));

        // Amended: the analyst gets the amendment as a mandatory requirement and builds; the human decisions
        // did not use up the automatic recovery budget (maxCycles 2, three clarification rounds).
        ApprovalGateway.submit(h.paths.root(), "clarification",
                new ApprovalDecision(Kind.AMEND, "pm", "", "users register through a registration form", null, Map.of()));
        var done = h.execute();
        assertThat(done.status).isEqualTo(RunStatus.COMPLETED);
        assertThat(analystFeedback.getLast()).contains(com.acme.orchestrator.agents.AgentContext.AMENDMENT_PREFIX +"users register through a registration form");
        assertThat(h.executionLog.stream().filter(e -> e.startsWith("clarification#"))).hasSize(2); // never re-run on its own
        assertThat(h.count("replan.redirected")).isEqualTo(2);
    }

    @Test
    void lineEndingsOnDiskAreNotAConflict() throws Exception {
        // A Windows checkout has CRLF on disk; agents see the content with LF. Seen live: every edit of an
        // existing file was rejected as a conflict, even with nothing else running.
        java.nio.file.Path root = java.nio.file.Files.createDirectories(tmp.resolve("ws"));
        java.nio.file.Files.writeString(root.resolve("pom.xml"), "<project>\r\n  <version>0.2.0</version>\r\n</project>\r\n");
        Workspace ws = new Workspace(root, java.nio.file.Files.createDirectories(tmp.resolve("snaps")));
        String seen = Workspace.tree(root).get("pom.xml");
        assertThat(seen).doesNotContain("\r");
        var edit = new com.acme.orchestrator.model.ChangeSet(List.of(new com.acme.orchestrator.model.ChangeSet.FileChange(
                "pom.xml", seen, seen.replace("0.2.0", "0.3.0"))));
        assertThat(ws.conflicts(edit)).isEmpty();
        var stale = new com.acme.orchestrator.model.ChangeSet(List.of(new com.acme.orchestrator.model.ChangeSet.FileChange(
                "pom.xml", seen.replace("0.2.0", "0.1.0"), seen.replace("0.2.0", "0.3.0"))));
        assertThat(ws.conflicts(stale)).containsExactly("pom.xml"); // a real difference still is one
    }

    @Test
    void parallelTasksThatCollideAreRedoneOneAtATimeWithoutUsingAttempts() throws Exception {
        // Three "independent" tasks that all edit the same file, as a planner may wrongly allow. Each attempt
        // proposes a change to shared.txt based on the code it started from; the first to finish wins.
        java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(3);
        Harness h = new Harness(tmp)
                .agent("writer", ctx -> {
                    if (ctx.execution() == 1) {
                        try {
                            together.await(5, java.util.concurrent.TimeUnit.SECONDS); // all three really run in parallel
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    return appendLine("src/shared.txt", ctx.stage()).apply(ctx);
                })
                .scenario(List.of(stage("a", "writer", List.of(), null, null, null, null, 1),
                        stage("b", "writer", List.of(), null, null, null, null, 1),
                        stage("c", "writer", List.of(), null, null, null, null, 1)), Map.of(), null);
        var s = h.start(Mode.SCRIPTED);

        // maxAttempts is 1, yet the run completes: conflicts did not use attempts, and the redo ran alone.
        assertThat(s.status).as(s.statusReason).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.count("retry.serialized")).isEqualTo(2);
        assertThat(java.nio.file.Files.readString(h.paths.workspace().resolve("src/shared.txt")).lines().sorted())
                .containsExactly("a", "b", "c"); // nobody's work was overwritten
    }

    @Test
    void aModelChangedWhileAStageRunsReachesTheStagesStartedAfterIt() throws Exception {
        Map<String, String> seen = new java.util.concurrent.ConcurrentHashMap<>();
        Harness h = new Harness(tmp);
        h.agent("A", ctx -> {
                    seen.put("a", ctx.settings().getOrDefault("model.implementer", "default"));
                    // A person changes the implementer's model while this stage is running.
                    ModelChanges.request(h.paths, "alice", Map.of("implementer", "github:openai/gpt-4.1"));
                    return artifact("a", Json.object());
                })
                .agent("B", ctx -> {
                    seen.put("b", ctx.settings().getOrDefault("model.implementer", "default"));
                    return artifact("b", Json.object());
                })
                .scenario(List.of(stage("a", "A", List.of()), stage("b", "B", List.of("a"))), Map.of(), null);

        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(seen).containsEntry("a", "default").containsEntry("b", "github:openai/gpt-4.1");
        assertThat(h.state.models).containsEntry("implementer", "github:openai/gpt-4.1");
        assertThat(ModelChanges.pending(h.paths)).isEmpty();
        var changed = h.audit().stream().filter(e -> e.path("action").asString().equals("models.changed")).toList();
        assertThat(changed).hasSize(1);
        assertThat(changed.getFirst().path("actor").asString()).isEqualTo("human:alice");
        assertThat(changed.getFirst().path("details").path("changes").path("implementer").asString())
                .isEqualTo("github:openai/gpt-4.1");
        assertThat(AuditLog.verify(h.paths.audit())).isEmpty();
    }

    @Test
    void modelChangesMadeWhileARunIsPausedApplyWhenItContinuesAndEmptyMeansTheDefault() throws Exception {
        List<String> seen = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        Harness h = new Harness(tmp).agent("A", ctx -> artifact("a", Json.object()))
                .agent("B", ctx -> {
                    seen.add(ctx.settings().getOrDefault("model.planner", "default") + " / "
                            + ctx.settings().getOrDefault("model.architect", "default"));
                    return artifact("b", Json.object());
                })
                .scenario(List.of(stage("a", "A", List.of(), null, ApprovalPolicy.ALWAYS, null, null, null),
                        stage("b", "B", List.of("a"))), Map.of(), null);
        assertThat(h.start(Mode.INBOX).status).isEqualTo(RunStatus.PAUSED_FOR_APPROVAL);

        // Two edits before the run continues: they merge, the later choice per role wins.
        ModelChanges.request(h.paths, "alice", Map.of("planner", "ollama:qwen2.5-coder:32b", "architect", "github:openai/gpt-4.1"));
        ModelChanges.request(h.paths, "alice", Map.of("architect", ""));
        assertThat(ModelChanges.pending(h.paths)).containsEntry("planner", "ollama:qwen2.5-coder:32b").containsEntry("architect", "");

        ApprovalGateway.submit(h.paths.root(), "a", APPROVE);
        assertThat(h.execute().status).isEqualTo(RunStatus.COMPLETED);
        assertThat(seen).containsExactly("ollama:qwen2.5-coder:32b / default");
        assertThat(h.state.models).containsEntry("planner", "ollama:qwen2.5-coder:32b").doesNotContainKey("architect");
    }

    @Test
    void checkpointPausesDurablyAndResumesAfterDecision() throws Exception {
        Harness h = new Harness(tmp).agent("A", ctx -> artifact("a", Json.object()))
                .agent("B", ctx -> artifact("b", Json.object()))
                .scenario(List.of(stage("a", "A", List.of(), null, ApprovalPolicy.ALWAYS, null, null, null),
                        stage("b", "B", List.of("a"))), Map.of(), null);
        assertThat(h.start(Mode.INBOX).status).isEqualTo(RunStatus.PAUSED_FOR_APPROVAL);
        assertThat(h.executionLog).containsExactly("a#1");
        assertThat(Files.exists(h.paths.root().resolve("approvals/a.request.json"))).isTrue();

        ApprovalGateway.submit(h.paths.root(), "a", APPROVE);
        assertThat(h.execute().status).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.audit()).anyMatch(e -> e.path("action").asString().equals("approval.approve")
                && e.path("actor").asString().equals("human:alice"));
    }

    @Test
    void standingApprovalAppliesOnlyAfterRecordedDecisionsAndIsMarkedInTheAudit() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Harness h = new Harness(tmp)
                .agent("writer", ctx -> file("src/A.java", "v" + calls.incrementAndGet()))
                .agent("tester", ctx -> artifact("testReport", Json.object().put("total", 1)
                        .put("failures", calls.get() == 1 ? 1 : 0).put("errors", 0)))
                .scenario(List.of(stage("build", "writer", List.of(), null, ApprovalPolicy.ALWAYS, null, null, null),
                        stage("check", "tester", List.of("build"), List.of("tests_passed"), null,
                                new FailurePolicy("build", null, 2), null, null)),
                        Map.of("build", List.of(APPROVE)), null);
        var s0 = h.scenario;
        h.scenario = new com.acme.orchestrator.model.ScenarioSpec(s0.id(), s0.type(), s0.title(), s0.requirement(),
                s0.baseline(), s0.conventions(), s0.autonomy(), s0.stages(), new com.acme.orchestrator.model.ScenarioSpec.Approvals(
                s0.approvals().decisions(), Map.of("build", new ApprovalDecision(Kind.APPROVE, "dana", "pre-approved", null,
                Map.of()))), s0.replay(), s0.directory());
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        var approvals = h.audit().stream().filter(e -> e.path("action").asString().equals("approval.approve")).toList();
        assertThat(approvals).hasSize(2);
        assertThat(approvals.get(0).path("actor").asString()).isEqualTo("human:alice");
        assertThat(approvals.get(1).path("actor").asString()).isEqualTo("human:dana");
        assertThat(approvals.get(1).path("details").path("comment").asString()).startsWith("[standing approval]");
    }

    @Test
    void rejectionFeedsTheCommentBackToTheAgentAndRetries() throws Exception {
        Harness h = new Harness(tmp)
                .agent("writer", ctx -> file("src/A.java", "attempt " + ctx.attempt() + " " + ctx.feedback()))
                .scenario(List.of(stage("build", "writer", List.of(), null, ApprovalPolicy.ALWAYS, null, null, 3)),
                        Map.of("build", List.of(new ApprovalDecision(Kind.REJECT, "bob", "use the new API", null, Map.of()),
                                APPROVE)), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(Files.readString(h.paths.workspace().resolve("src/A.java")))
                .startsWith("attempt 2").contains("rejected by bob: use the new API");
        assertThat(h.count("workspace.rolled_back")).isEqualTo(1);
    }

    @Test
    void amendmentReopensUpstreamAndOnlyStaleStagesRunAgain() throws Exception {
        Harness h = new Harness(tmp)
                .agent("analyst", ctx -> artifact("spec", Json.object().set("amendments", Json.valueToTree(ctx.amendments()))))
                .agent("static", ctx -> artifact("glossary", Json.object().put("fixed", true)))
                .agent("designer", ctx -> artifact("design", Json.object().put("specAmendments",
                        ctx.artifact("spec").orElseThrow().path("amendments").size())))
                .scenario(List.of(stage("requirements", "analyst", List.of()),
                        stage("glossary", "static", List.of()),
                        stage("design", "designer", List.of("requirements", "glossary"), null, ApprovalPolicy.ALWAYS,
                                null, null, null)),
                        Map.of("design", List.of(new ApprovalDecision(Kind.AMEND, "lead", "spec gap", "Expired links return 410",
                                "requirements", Map.of()), APPROVE)), null);
        var s = h.start(Mode.SCRIPTED);
        assertThat(s.status).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.executionLog).containsOnlyOnce("glossary#1"); // unaffected by the amendment: not re-run
        assertThat(h.executionLog).contains("requirements#2", "design#2");
        var design = ContextStore.open(h.paths.context()).latest("design").orElseThrow();
        assertThat(design.value().path("specAmendments").asInt()).isEqualTo(1);
        assertThat(h.count("replan.amended")).isEqualTo(1);
    }

    @Test
    void upstreamRerunWithChangedOutputMarksSucceededDownstreamStale() throws Exception {
        AtomicInteger version = new AtomicInteger();
        Harness h = new Harness(tmp)
                .agent("A", ctx -> artifact("a", Json.object().put("v", version.incrementAndGet())))
                .agent("B", ctx -> artifact("b", Json.object()))
                .agent("C", ctx -> artifact("c", Json.object()))
                .scenario(List.of(stage("a", "A", List.of()), stage("b", "B", List.of("a")),
                        stage("c", "C", List.of("b"), null, ApprovalPolicy.ALWAYS, null, null, null)),
                        Map.of("c", List.of(new ApprovalDecision(Kind.AMEND, "lead", "redo a", "more detail", "a", Map.of()),
                                APPROVE)), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.executionLog).contains("b#2"); // b consumed a@v1; a@v2 differs, so b re-runs
        assertThat(h.count("replan.stale")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void killSwitchSafeStopsAndResumeContinues() throws Exception {
        Harness h = new Harness(tmp);
        h.agent("A", ctx -> {
            try {
                Files.writeString(h.paths.stopFile(), "operator"); // engaged while the stage runs
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return artifact("a", Json.object());
        }).agent("B", ctx -> artifact("b", Json.object()))
                .scenario(List.of(stage("a", "A", List.of()), stage("b", "B", List.of("a"))), Map.of(), null);
        var s = h.start(Mode.SCRIPTED);
        assertThat(s.status).isEqualTo(RunStatus.SAFE_STOPPED);
        assertThat(s.statusReason).contains("kill switch");
        assertThat(h.executionLog).doesNotContain("b#1");

        Files.delete(h.paths.stopFile());
        h.agents.put("A", h.agents.get("B")); // the stop-engaging agent is not needed again
        assertThat(h.execute().status).isEqualTo(RunStatus.COMPLETED);
    }

    @Test
    void criticalPolicyViolationSafeStopsWithoutTouchingWorkspace() throws Exception {
        Harness h = new Harness(tmp)
                .agent("writer", ctx -> file("src/Config.java", "String password = \"hunter2hunter2hunter2\";"))
                .scenario(List.of(stage("build", "writer", List.of())), Map.of(), null);
        var s = h.start(Mode.SCRIPTED);
        assertThat(s.status).isEqualTo(RunStatus.SAFE_STOPPED);
        assertThat(s.statusReason).contains("SEC-001");
        assertThat(Files.exists(h.paths.workspace().resolve("src/Config.java"))).isFalse();
    }

    @Test
    void writesOutsideTheAgentScopeAreBlockedAndRetried() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Harness h = new Harness(tmp)
                .agent("writer", ctx -> calls.incrementAndGet() == 1 ? file(".github/workflows/ci.yml", "x")
                        : file("src/Ok.java", "ok"))
                .scenario(List.of(stage("build", "writer", List.of())), Map.of(), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.count("change.blocked")).isEqualTo(1);
        assertThat(Files.exists(h.paths.workspace().resolve(".github/workflows/ci.yml"))).isFalse();
    }

    @Test
    void executionBudgetSafeStops() throws Exception {
        Harness h = new Harness(tmp).agent("A", ctx -> artifact("a", Json.object()))
                .agent("B", ctx -> artifact("b", Json.object()))
                .scenario(List.of(stage("a", "A", List.of()), stage("b", "B", List.of("a"))), Map.of(), 1);
        var s = h.start(Mode.SCRIPTED);
        assertThat(s.status).isEqualTo(RunStatus.SAFE_STOPPED);
        assertThat(s.statusReason).contains("budget");
    }

    @Test
    void hungAgentTimesOutAndIsRetried() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Harness h = new Harness(tmp).agent("slow", ctx -> {
            if (calls.incrementAndGet() == 1) {
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return artifact("a", Json.object());
        }).scenario(List.of(new StageSpec("a", "slow", null, null, null, null, null, null, 2, 1, null)), Map.of(), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.count("stage.timeout")).isEqualTo(1);
    }

    @Test
    void promotionHappensOnlyAfterApprovalAndRefusesADriftedTarget() throws Exception {
        Harness h = new Harness(tmp).agent("writer", ctx -> file("src/App.java", "app"))
                .promotingAgent("promoter")
                .scenario(List.of(stage("build", "writer", List.of()),
                        stage("release", "promoter", List.of("build"), null, ApprovalPolicy.ALWAYS, null, null, null)),
                        Map.of(), null);
        assertThat(h.start(Mode.INBOX).status).isEqualTo(RunStatus.PAUSED_FOR_APPROVAL);
        assertThat(Files.exists(h.target.resolve("src/App.java"))).isFalse(); // nothing leaves the sandbox unapproved

        Files.writeString(h.target.resolve("hotfix.txt"), "someone changed the target meanwhile");
        ApprovalGateway.submit(h.paths.root(), "release", APPROVE);
        var s = h.execute();
        assertThat(s.status).isEqualTo(RunStatus.SAFE_STOPPED);
        assertThat(s.statusReason).contains("changed since the run started");
        assertThat(Files.exists(h.target.resolve("src/App.java"))).isFalse();
    }

    @Test
    void approvedReleaseIsPromotedToTarget() throws Exception {
        Harness h = new Harness(tmp).agent("writer", ctx -> file("src/App.java", "app"))
                .promotingAgent("promoter")
                .scenario(List.of(stage("build", "writer", List.of()),
                        stage("release", "promoter", List.of("build"), null, ApprovalPolicy.ALWAYS, null, null, null)),
                        Map.of("release", List.of(APPROVE)), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(Files.readString(h.target.resolve("src/App.java"))).isEqualTo("app");
        assertThat(h.count("release.promoted")).isEqualTo(1);
    }

    static tools.jackson.databind.node.ObjectNode task(String id, List<String> deps, String... reqs) {
        var t = Json.object().put("id", id).put("title", "Task " + id);
        t.set("dependsOn", Json.valueToTree(deps));
        t.set("requirements", Json.valueToTree(List.of(reqs)));
        return t;
    }

    @Test
    void anApprovedPlanBecomesTaskStagesThatRunInDependencyOrderBeforeIntegration() throws Exception {
        var plan = Json.object();
        plan.set("tasks", Json.array().add(task("T1", List.of())).add(task("T2", List.of("T1"))).add(task("T3", List.of())));
        Harness h = new Harness(tmp)
                .agent("planner", ctx -> artifact("plan", plan))
                .agent("writer", ctx -> file("src/" + ctx.stage() + ".java", ctx.stage()))
                .agent("tester", ctx -> artifact("testReport", Json.object().put("total", 1)))
                .scenario(List.of(stage("plan", "planner", List.of(), null, ApprovalPolicy.ALWAYS, null, null, 1),
                        stage("implement", "writer", List.of("plan")),
                        stage("verify", "tester", List.of("implement"))),
                        Map.of("plan", List.of(APPROVE)), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.count("replan.expanded")).isEqualTo(1);
        // Every task ran once, T2 after T1, and integration after all of them.
        List<String> order = h.executionLog.stream().map(e -> e.substring(0, e.indexOf('#'))).toList();
        assertThat(order).containsSubsequence("plan", "task-T1", "task-T2", "implement", "verify");
        assertThat(order.indexOf("task-T3")).isBetween(order.indexOf("plan"), order.indexOf("implement"));
        assertThat(order).filteredOn(s -> s.startsWith("task-")).hasSize(3);
        // Tasks inherit the integration stage's agent; the graph is rebuilt identically on resume.
        assertThat(h.state.insertedStages).extracting(StageSpec::agent).containsOnly("writer");
        var rebuilt = RunExecution.buildGraph(h.scenario, h.state);
        assertThat(rebuilt.stage("task-T2").dependsOn()).containsExactly("plan", "task-T1");
        assertThat(rebuilt.stage("implement").dependsOn()).contains("plan", "task-T1", "task-T2", "task-T3");
    }

    /** Appends a line to a shared file, computed against the snapshot the stage started from. */
    static java.util.function.Function<com.acme.orchestrator.agents.AgentContext, com.acme.orchestrator.agents.AgentResult>
            appendLine(String path, String line) {
        return ctx -> {
            String before = ctx.files().get(path);
            return new com.acme.orchestrator.agents.AgentResult().changes(new com.acme.orchestrator.model.ChangeSet(
                    List.of(new com.acme.orchestrator.model.ChangeSet.FileChange(path, before,
                            (before == null ? "" : before) + line + "\n"))));
        };
    }

    @Test
    void parallelStagesEditingTheSameFileNeverOverwriteEachOther() throws Exception {
        java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(2);
        java.util.function.Function<com.acme.orchestrator.agents.AgentContext, com.acme.orchestrator.agents.AgentResult> waitForBoth =
                ctx -> {
                    if (ctx.execution() == 1) {
                        try {
                            together.await(5, java.util.concurrent.TimeUnit.SECONDS); // both start from the same snapshot
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    return null;
                };
        Harness h = new Harness(tmp)
                .agent("writer", ctx -> {
                    if (!ctx.stage().equals("base")) {
                        waitForBoth.apply(ctx);
                    }
                    return appendLine("src/app.yml", ctx.stage()).apply(ctx);
                })
                .scenario(List.of(stage("base", "writer", List.of()),
                        stage("a", "writer", List.of("base")), stage("b", "writer", List.of("base"))), Map.of(), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        // One of the two was computed against a stale file: rejected, retried on the current code.
        assertThat(h.count("change.conflict")).isEqualTo(1);
        String merged = Files.readString(h.paths.workspace().resolve("src/app.yml"));
        assertThat(merged).contains("base", "a", "b");
    }

    @Test
    void aReopenedStageGetsEveryEarlierFindingSoOneFixCannotUndoAnother() throws Exception {
        // Seen live: security blocked pass 1, verify failed pass 2; each reopen rolled the code back and the next
        // pass saw only the latest finding, so the fixes alternated. Pass 3 must see both findings.
        AtomicInteger build = new AtomicInteger();
        List<List<String>> feedbackSeen = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        Harness h = new Harness(tmp)
                .agent("writer", ctx -> {
                    feedbackSeen.add(List.copyOf(ctx.feedback()));
                    return file("src/A.java", "v" + build.incrementAndGet());
                })
                .agent("security", ctx -> artifact("securityReport", Json.object()
                        .put("blocking", build.get() == 1 ? 1 : 0).set("blockingFindings", Json.array().add("SQL-FINDING"))))
                .agent("tester", ctx -> artifact("testReport", Json.object().put("total", 1)
                        .put("failures", build.get() == 2 ? 1 : 0).set("failed", Json.array().add("REQ-10-UNPROVEN"))))
                .scenario(List.of(stage("build", "writer", List.of()),
                        stage("sec", "security", List.of("build"), List.of("no_blocking_findings"), null,
                                new FailurePolicy("build", null, 2), null, 1),
                        stage("ver", "tester", List.of("build", "sec"), List.of("tests_passed"), null,
                                new FailurePolicy("build", null, 2), null, 1)), Map.of(), null);
        assertThat(h.start(Mode.SCRIPTED).status).isEqualTo(RunStatus.COMPLETED);
        assertThat(feedbackSeen).hasSize(3);
        assertThat(String.join(" ", feedbackSeen.get(2))).contains("SQL-FINDING", "REQ-10-UNPROVEN", "Still required");
    }

    @Test
    void everyUserFacingSurfaceIsInOrOutOfScopeForAStatedReason() {
        var spec = Json.object();
        spec.set("requirements", Json.array().add(Json.object().put("id", "REQ-1")));
        assertThat(GateEvaluator.surfacesDeclared(spec)).contains("does not say how people reach the product");

        // No reason given: silence in the request is not one.
        spec.set("surfaces", Json.array()
                .add(surface("rest-api", "integrating developers", "in-scope", "stated in the request"))
                .add(surface("web", "end users in a browser", "out-of-scope", "Not mentioned in the request.")));
        assertThat(GateEvaluator.surfacesDeclared(spec)).contains("web for end users in a browser is out-of-scope with no reason");

        // Built only when needed: a judgment of need is a reason, in either direction.
        spec.set("surfaces", Json.array()
                .add(surface("rest-api", "integrating developers", "in-scope", "stated in the request"))
                .add(surface("web", "end users in a browser", "out-of-scope",
                        "not needed: links are created by partner systems, and visitors only follow redirects")));
        assertThat(GateEvaluator.surfacesDeclared(spec)).isNull();
        spec.set("surfaces", Json.array()
                .add(surface("web", "marketing staff", "in-scope", "staff who do not write code create the links")));
        assertThat(GateEvaluator.surfacesDeclared(spec)).isNull();

        spec.set("surfaces", Json.array().add(surface("rest-api", "developers", "in-scope", "default")));
        assertThat(GateEvaluator.surfacesDeclared(spec)).contains("with no reason");

        spec.set("surfaces", Json.array().add(surface("web", "end users", "maybe", "request")));
        assertThat(GateEvaluator.surfacesDeclared(spec)).contains("scope must be in-scope or out-of-scope");

        // Still asking: the open questions decide first.
        spec.set("openQuestions", Json.array().add(Json.object().put("id", "Q1")));
        spec.remove("surfaces");
        assertThat(GateEvaluator.surfacesDeclared(spec)).isNull();
    }

    static tools.jackson.databind.node.ObjectNode surface(String kind, String audience, String scope, String basis) {
        return Json.object().put("kind", kind).put("audience", audience).put("scope", scope).put("basis", basis);
    }

    @Test
    void theStructureOfAPlanIsCheckedBeforeAnyoneApprovesIt() {
        var spec = Json.object();
        spec.set("requirements", Json.array().add(Json.object().put("id", "REQ-1")).add(Json.object().put("id", "REQ-2")));
        var good = Json.object();
        good.set("tasks", Json.array().add(task("T1", List.of(), "REQ-1")).add(task("T2", List.of("T1"), "REQ-2")));
        assertThat(GateEvaluator.planValid(good, spec)).isNull();
        var cyclic = Json.object();
        cyclic.set("tasks", Json.array().add(task("T1", List.of("T2"), "REQ-1")).add(task("T2", List.of("T1"), "REQ-2")));
        assertThat(GateEvaluator.planValid(cyclic, spec)).contains("cycle");
        var gaps = Json.object();
        gaps.set("tasks", Json.array().add(task("T1", List.of("T9"), "REQ-1")).add(task("T1", List.of())));
        assertThat(GateEvaluator.planValid(gaps, spec)).contains("duplicate task id T1", "unknown task T9",
                "requirements no task delivers: [REQ-2]");
        assertThat(GateEvaluator.planValid(Json.object(), spec)).contains("no tasks");
    }

    @Test
    void aRevisedPlanReplacesTheTaskStagesOfTheEarlierOne() throws Exception {
        AtomicInteger version = new AtomicInteger();
        Harness h = new Harness(tmp)
                .agent("planner", ctx -> {
                    var plan = Json.object();
                    plan.set("tasks", version.incrementAndGet() == 1
                            ? Json.array().add(task("A", List.of())).add(task("B", List.of("A")))
                            : Json.array().add(task("C", List.of())));
                    return artifact("plan", plan);
                })
                .agent("writer", ctx -> file("src/" + ctx.stage() + ".java", ctx.stage() + "#" + ctx.execution()))
                .scenario(List.of(stage("plan", "planner", List.of(), null, ApprovalPolicy.ALWAYS, null, null, 2),
                        stage("implement", "writer", List.of("plan"), null, ApprovalPolicy.ALWAYS, null, null, 2)),
                        Map.of("plan", List.of(APPROVE, APPROVE),
                                // Reviewing the integrated result, the tech lead sends the plan back.
                                "implement", List.of(new ApprovalDecision(Kind.AMEND, "tl", "re-slice", "Deliver C first",
                                        "plan", Map.of()), APPROVE)), null);
        var end = h.start(Mode.SCRIPTED);
        assertThat(end.status).as(String.valueOf(end.statusReason) + " " + h.executionLog).isEqualTo(RunStatus.COMPLETED);
        assertThat(h.count("replan.expanded")).isEqualTo(2);
        assertThat(h.state.stages.keySet()).contains("task-C").doesNotContain("task-A", "task-B");
        var rebuilt = RunExecution.buildGraph(h.scenario, h.state);
        assertThat(rebuilt.stage("implement").dependsOn()).containsExactlyInAnyOrder("plan", "task-C");
        assertThat(rebuilt.contains("task-A")).isFalse();
    }
}
