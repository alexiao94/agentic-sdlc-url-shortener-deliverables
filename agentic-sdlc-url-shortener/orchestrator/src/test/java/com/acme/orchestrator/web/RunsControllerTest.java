package com.acme.orchestrator.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.OrchestratorService;
import com.acme.orchestrator.governance.ApprovalGateway;
import com.acme.orchestrator.governance.PolicyEngine;
import com.acme.orchestrator.model.RunState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The web console's API: starting a build from a request, listing runs, rendering checkpoints. */
class RunsControllerTest {

    static final com.acme.orchestrator.agents.llm.ModelRouter ROUTER = new com.acme.orchestrator.agents.llm.ModelRouter(
            Map.of(), "anthropic:claude-opus-5-5", List.of("anthropic", "github"), ref -> null);

    @TempDir
    Path tmp;

    OrchestratorService service() {
        return new OrchestratorService(List.of(), new PolicyEngine(), null, tmp.resolve("runs").toString(),
                tmp.resolve("svc").toString(), Path.of("..", "scenarios", "conventions.md").toString(), 1);
    }

    @Test
    void aRequestTypedInTheConsoleStartsARecordedRunAndAnEmptyOneIsRefused() throws Exception {
        var service = service();
        var controller = new RunsController(service, ROUTER);
        assertThat(controller.build(new RunsController.BuildRequest("  ", null, null)).getStatusCode().value()).isEqualTo(400);
        var response = controller.build(new RunsController.BuildRequest("Build a URL shortener", null, null));
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        String runId = response.getBody().get("runId");
        assertThat(runId).startsWith("build-");
        assertThat(Files.exists(service.paths(runId).root().resolve("scenario.yaml"))).isTrue();
        assertThat(controller.drain(60)).isTrue();
        // No agents are registered in this test, so the run stops safely at its first stage.
        assertThat(service.status(runId).status).isIn(RunState.RunStatus.SAFE_STOPPED, RunState.RunStatus.FAILED);
    }

    OrchestratorService pullRequestService() {
        return new OrchestratorService(List.of(), new PolicyEngine(), null, tmp.resolve("runs").toString(),
                tmp.resolve("svc").toString(), Path.of("..", "scenarios", "conventions.md").toString(), 1,
                RunState.RELEASE_PULL_REQUEST, "main", com.acme.orchestrator.support.CommandRunner.SYSTEM);
    }

    @Test
    void releasingByPullRequestAddsAMergeCheckpointThatOnlyGitHubDecides() throws Exception {
        var service = pullRequestService();
        var run = service.createFromPrompt("Add a web interface", ApprovalGateway.Mode.INBOX, null, null);
        assertThat(run.releaseMode).isEqualTo(RunState.RELEASE_PULL_REQUEST);
        assertThat(Files.readString(service.paths(run.runId).root().resolve("scenario.yaml"))).contains("merge-gate");

        var st = new RunState.StageState("merge");
        st.status = RunState.StageStatus.AWAITING_APPROVAL;
        RunState state = service.status(run.runId);
        state.stages.put("merge", st);
        com.acme.orchestrator.engine.RunPaths.saveState(service.paths(run.runId), state);
        var manual = new com.acme.orchestrator.model.ApprovalDecision(com.acme.orchestrator.model.ApprovalDecision.Kind.APPROVE,
                "alex", "looks good", null, null, Map.of());
        var refused = new RunsController(service, ROUTER).decide(run.runId, "merge", manual);
        assertThat(refused.getStatusCode().value()).isEqualTo(400);
        assertThat(refused.getBody().get("error")).contains("decided on GitHub");

        // Releasing into the folder: no pull request, so no merge checkpoint.
        var folder = service().createFromPrompt("Add a web interface", ApprovalGateway.Mode.INBOX, null, null);
        assertThat(folder.releaseMode).isNull();
        assertThat(Files.readString(service().paths(folder.runId).root().resolve("scenario.yaml"))).doesNotContain("merge-gate");
    }

    @Test
    void mergingThePullRequestApprovesTheReleaseAndClosingItRejectsIt() {
        var merged = new com.acme.orchestrator.release.PullRequests.Status("u", 7, "MERGED", "alex", "abc123", "", "passing", List.of());
        var approval = PullRequestWatcher.decisionFor(merged).orElseThrow();
        assertThat(approval.decision()).isEqualTo(com.acme.orchestrator.model.ApprovalDecision.Kind.APPROVE);
        assertThat(approval.approver()).isEqualTo("github:alex"); // the person who merged is the approver of record
        assertThat(approval.comment()).contains("abc123", "CI passing");

        var closed = new com.acme.orchestrator.release.PullRequests.Status("u", 7, "CLOSED", null, null, "", "failing", List.of("t"));
        assertThat(PullRequestWatcher.decisionFor(closed).orElseThrow().decision())
                .isEqualTo(com.acme.orchestrator.model.ApprovalDecision.Kind.REJECT);
        var open = new com.acme.orchestrator.release.PullRequests.Status("u", 7, "OPEN", null, null, "", "pending", List.of());
        assertThat(PullRequestWatcher.decisionFor(open)).isEmpty();
    }

    @Test
    void runsAreListedNewestFirstWithWhatTheyWereAskedToDo() throws Exception {
        var service = service();
        var older = service.createFromPrompt("First request", ApprovalGateway.Mode.INBOX, null, null);
        var newer = service.createFromPrompt("Second request", ApprovalGateway.Mode.INBOX, null, null);
        stamp(service, older.runId, "2026-01-01T00:00:00Z");
        stamp(service, newer.runId, "2026-06-01T00:00:00Z");
        List<Map<String, Object>> list = new RunsController(service, ROUTER).list();
        assertThat(list).extracting(m -> m.get("title")).containsExactly("Second request", "First request");
    }

    @Test
    void aRunRecordsTheModelsChosenPerRoleAndAProviderOffPolicyIsRefused() throws Exception {
        var service = service();
        var controller = new RunsController(service, ROUTER);
        assertThat(controller.modelOptions()).containsEntry("allowedProviders", List.of("anthropic", "github"));
        var response = controller.build(new RunsController.BuildRequest("Build a URL shortener", null,
                Map.of("implementer", "github:openai/gpt-4.1", "planner", "")));
        String runId = response.getBody().get("runId");
        assertThat(controller.drain(60)).isTrue();
        assertThat(service.status(runId).models).containsExactly(Map.entry("implementer", "github:openai/gpt-4.1"));
        var other = new RunsController(service, ROUTER);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> other.build(new RunsController.BuildRequest("x", null,
                Map.of("architect", "acme:secret-model")))).hasMessageContaining("not allowed by policy");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> other.build(new RunsController.BuildRequest("x", null,
                Map.of("reviewer", "github:openai/gpt-4.1")))).hasMessageContaining("unknown agent role");
        other.drain(5);
    }

    @Test
    @SuppressWarnings("unchecked")
    void modelsCanBeChangedMidRunWithTheSameChecksAsAtTheStart() throws Exception {
        var service = service();
        var controller = new RunsController(service, ROUTER);
        var run = service.createFromPrompt("Build a URL shortener", ApprovalGateway.Mode.INBOX, null, null,
                Map.of("planner", "github:openai/gpt-4.1"));

        var response = controller.changeModels(run.runId, "alex", Map.of("implementer", "github:openai/gpt-4.1", "planner", ""));
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        var models = controller.runModels(run.runId);
        assertThat((Map<String, Object>) models.get("pending")).containsEntry("implementer", "github:openai/gpt-4.1").containsEntry("planner", "");
        assertThat((Map<String, Object>) models.get("models")).containsEntry("planner", "github:openai/gpt-4.1")
                .containsEntry("architect", "anthropic:claude-opus-5-5"); // chosen, or the default
        assertThat(com.acme.orchestrator.governance.AuditLog.read(service.paths(run.runId).audit()))
                .anyMatch(e -> e.path("action").asString().equals("models.change_requested")
                        && e.path("actor").asString().equals("human:alex"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.changeModels(run.runId, "alex",
                Map.of("architect", "acme:secret-model"))).hasMessageContaining("not allowed by policy");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.changeModels(run.runId, "alex",
                Map.of("reviewer", "github:openai/gpt-4.1"))).hasMessageContaining("unknown agent role");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.changeModels(run.runId, " ",
                Map.of("architect", ""))).hasMessageContaining("who");

        RunState done = service.status(run.runId);
        done.status = RunState.RunStatus.COMPLETED;
        com.acme.orchestrator.engine.RunPaths.saveState(service.paths(run.runId), done);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.changeModels(run.runId, "alex",
                Map.of("architect", ""))).hasMessageContaining("completed");
    }

    @Test
    void reviewersCanReadWorkspaceFilesButNothingOutsideIt() throws Exception {
        var service = service();
        var run = service.createFromPrompt("x", ApprovalGateway.Mode.INBOX, null, null);
        Path ws = service.paths(run.runId).workspace();
        Files.createDirectories(ws.resolve("src/main/resources/db/migration"));
        Files.writeString(ws.resolve("src/main/resources/db/migration/V1__links.sql"), "CREATE TABLE links (id BIGINT);");
        Files.createDirectories(ws.resolve("target/classes"));
        Files.writeString(ws.resolve("target/classes/A.class"), "x");
        Files.writeString(tmp.resolve("secret.txt"), "do not serve");
        var controller = new RunsController(service, ROUTER);
        assertThat(controller.tree(run.runId)).extracting(m -> m.get("path"))
                .containsExactly("src/main/resources/db/migration/V1__links.sql"); // build output hidden
        assertThat(controller.file(run.runId, "src/main/resources/db/migration/V1__links.sql").getBody()).contains("CREATE TABLE");
        for (String bad : List.of("../../../secret.txt", "..\\..\\secret.txt", "C:/Windows/win.ini", "/etc/passwd")) {
            assertThat(controller.file(run.runId, bad).getStatusCode().value()).as(bad).isEqualTo(400);
        }
        assertThat(controller.file(run.runId, "missing.txt").getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void usageIsSummedPerStageFromTheRecordedProvenance() throws Exception {
        var service = service();
        var run = service.createFromPrompt("x", ApprovalGateway.Mode.INBOX, null, null);
        var log = new com.acme.orchestrator.governance.AuditLog(service.paths(run.runId).audit());
        for (String tokens : List.of("in=10 out=5 cacheRead=100 cacheWrite=20", "in=1 out=2 cacheRead=300 cacheWrite=0")) {
            log.record(run.runId, "task-T1", "agent:implementer-llm", "stage.output", Map.of("summary", "s",
                    "provenance", Map.of("provider", "anthropic", "model", "claude-opus-5-5", "tokens", tokens, "turns", "4")));
        }
        var row = new RunsController(service, ROUTER).usage(run.runId).getFirst();
        assertThat(row).containsEntry("stage", "task-T1").containsEntry("outputs", 2L).containsEntry("in", 11L)
                .containsEntry("out", 7L).containsEntry("cacheRead", 400L).containsEntry("cacheWrite", 20L).containsEntry("turns", 8L);
    }

    @Test
    void eachAgentsLatestStepsAreServedRunningStagesFirst() throws Exception {
        var service = service();
        var run = service.createFromPrompt("x", ApprovalGateway.Mode.INBOX, null, null);
        RunState s = service.status(run.runId);
        String done = "requirements";
        String busy = "task-T2";
        s.stages.put(done, new RunState.StageState(done));
        s.stages.put(busy, new RunState.StageState(busy));
        s.stages.put("design", new RunState.StageState("design"));   // never ran: not listed
        s.stages.get(done).executions = 2;
        s.stages.get(done).status = RunState.StageStatus.SUCCEEDED;
        s.stages.get(busy).executions = 1;
        s.stages.get(busy).status = RunState.StageStatus.RUNNING;
        com.acme.orchestrator.engine.RunPaths.saveState(service.paths(run.runId), s);
        Path dir = service.paths(run.runId).activity();
        com.acme.orchestrator.agents.ActivityLog.at(com.acme.orchestrator.agents.ActivityLog.file(dir, done, 1)).note("note", "old run");
        com.acme.orchestrator.agents.ActivityLog.at(com.acme.orchestrator.agents.ActivityLog.file(dir, done, 2)).note("done", "finished");
        var busyLog = com.acme.orchestrator.agents.ActivityLog.at(com.acme.orchestrator.agents.ActivityLog.file(dir, busy, 1));
        busyLog.note("start", "started");
        busyLog.note("write", "Writing src/A.java (3 lines)");

        var feeds = new RunsController(service, ROUTER).activity(run.runId, 10);
        assertThat(feeds).extracting(f -> f.get("stage")).containsExactly(busy, done);
        assertThat(feeds.get(0).get("entries").toString()).contains("Writing src/A.java");
        // Only the latest execution of a stage is shown.
        assertThat(feeds.get(1).get("entries").toString()).contains("finished").doesNotContain("old run");
    }

    @Test
    void theGraphIncludesStagesAddedByReplanningInExecutionOrderWithTheirStatus() throws Exception {
        var service = service();
        var run = service.createFromPrompt("x", ApprovalGateway.Mode.INBOX, null, null);
        RunState s = service.status(run.runId);
        // What re-planning records when the plan has a task: a stage before 'implement' that needs the plan.
        s.insertedStages.add(new com.acme.orchestrator.model.StageSpec("task-T1", "implementer-llm", null,
                List.of("plan"), null, null, null, null, null, null, null));
        s.addedDependencies.computeIfAbsent("implement", k -> new java.util.ArrayList<>()).add("task-T1");
        var task = new RunState.StageState("task-T1");
        task.status = RunState.StageStatus.RUNNING;
        task.executions = 1;
        task.attempts = 1;
        s.stages.put("task-T1", task);
        com.acme.orchestrator.engine.RunPaths.saveState(service.paths(run.runId), s);

        @SuppressWarnings("unchecked")
        var nodes = (List<Map<String, Object>>) new RunsController(service, ROUTER).graph(run.runId).get("nodes");
        List<Object> ids = nodes.stream().map(n -> n.get("id")).toList();
        assertThat(ids).contains("plan", "task-T1", "implement", "verify");
        assertThat(ids.indexOf("plan")).isLessThan(ids.indexOf("task-T1"));
        assertThat(ids.indexOf("task-T1")).isLessThan(ids.indexOf("implement"));
        Map<String, Map<String, Object>> byId = new java.util.HashMap<>();
        nodes.forEach(n -> byId.put((String) n.get("id"), n));
        assertThat(byId.get("task-T1")).containsEntry("status", "RUNNING").containsEntry("addedByReplanning", true)
                .containsEntry("dependsOn", List.of("plan"));
        assertThat((List<Object>) byId.get("implement").get("dependsOn")).contains("plan", "task-T1");
        assertThat(byId.get("implement")).containsEntry("addedByReplanning", false).containsEntry("status", "PENDING");
        // A failing verify reopens the implementation: the console draws it as the loop back.
        assertThat(byId.get("verify")).containsEntry("reopens", "implement");
    }

    private static void stamp(OrchestratorService service, String runId, String startedAt) {
        RunState s = service.status(runId);
        s.startedAt = java.time.Instant.parse(startedAt);
        com.acme.orchestrator.engine.RunPaths.saveState(service.paths(runId), s);
    }
}
