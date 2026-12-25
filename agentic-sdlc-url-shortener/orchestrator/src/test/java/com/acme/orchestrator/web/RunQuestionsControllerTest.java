package com.acme.orchestrator.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.acme.orchestrator.OrchestratorService;
import com.acme.orchestrator.agents.llm.LlmGateway;
import com.acme.orchestrator.agents.llm.ModelRouter;
import com.acme.orchestrator.engine.RunPaths;
import com.acme.orchestrator.governance.ApprovalGateway;
import com.acme.orchestrator.governance.PolicyEngine;
import com.acme.orchestrator.model.RunState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The run's chat: questions at any time, answered in the background, kept with the run. */
class RunQuestionsControllerTest {

    @TempDir
    Path tmp;

    /** Answers every question with its number, and keeps the brief, so the test sees what the model was told. */
    static final class Echo implements LlmGateway {
        final List<String> briefs = new ArrayList<>();

        @Override
        public <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens) {
            throw new UnsupportedOperationException();
        }

        @Override
        public synchronized ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns) {
            briefs.add(user);
            return new ToolLoop("Answer " + briefs.size(), "fake-model", 100, 20, 1);
        }
    }

    @Test
    void questionsAreAnsweredWhateverTheRunIsDoingAndTheConversationIsPassedOn() throws Exception {
        var service = new OrchestratorService(List.of(), new PolicyEngine(), null, tmp.resolve("runs").toString(),
                tmp.resolve("svc").toString(), Path.of("..", "scenarios", "conventions.md").toString(), 1);
        var run = service.createFromPrompt("Move the load test out of CI", ApprovalGateway.Mode.INBOX, null, null);
        Echo llm = new Echo();
        var controller = new RunQuestionsController(service, ModelRouter.fixed(llm));
        // A question asked at a checkpoint before the chat covered the whole run, kept per checkpoint.
        Path legacy = service.paths(run.runId).root().resolve("questions/task-T2/001.json");
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, "{\"id\":1,\"by\":\"Alex\",\"question\":\"What changes did you make?\","
                + "\"askedAt\":\"2026-01-01T00:00:00Z\",\"status\":\"answered\",\"answer\":\"It removed the warm-up.\"}");

        // Nothing waiting: the run has only been created. Questions are still welcome.
        var first = controller.ask(run.runId, new RunQuestionsController.Question("What will this run do?", "Alex"));
        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(first.getBody().path("status").asString()).isEqualTo("pending");
        assertThat(first.getBody().path("checkpoint").isNull()).isTrue();
        assertThat(first.getBody().path("id").asInt()).isEqualTo(1);   // numbered among the chat's own questions
        waitAnswered(controller, run.runId, 2);
        assertThat(llm.briefs.get(0)).contains("What will this run do?", "Move the load test out of CI",
                "None at the time of reading", "Q: What changes did you make?", "A: It removed the warm-up.");

        // Now a checkpoint is waiting: the next answer sees it, and the conversation so far.
        RunState s = service.status(run.runId);
        var st = new RunState.StageState("requirements");
        st.status = RunState.StageStatus.AWAITING_APPROVAL;
        s.stages.put("requirements", st);
        RunPaths.saveState(service.paths(run.runId), s);
        Path request = service.paths(run.runId).root().resolve("approvals").resolve("requirements.request.json");
        Files.createDirectories(request.getParent());
        Files.writeString(request, "{\"stage\":\"requirements\",\"reasons\":[\"stage requires sign-off\"],"
                + "\"details\":{\"spec\":{\"requirements\":[{\"id\":\"REQ-5\"}]}}}");
        var second = controller.ask(run.runId, new RunQuestionsController.Question("Can REQ-5 be tested?", "Alex"));
        assertThat(second.getBody().path("checkpoint").asString()).isEqualTo("requirements");
        waitAnswered(controller, run.runId, 3);
        assertThat(llm.briefs.get(1)).contains("Checkpoint waiting for a decision: requirements", "REQ-5",
                "Q: What will this run do?", "A: Answer 1", "Can REQ-5 be tested?");

        var list = controller.list(run.runId);
        assertThat(list).hasSize(3);
        // Oldest first, the earlier checkpoint question included and marked with its checkpoint.
        assertThat(list.get(0).path("question").asString()).isEqualTo("What changes did you make?");
        assertThat(list.get(0).path("checkpoint").asString()).isEqualTo("task-T2");
        assertThat(list.get(2).path("status").asString()).isEqualTo("answered");
        assertThat(list.get(2).path("answer").asString()).isEqualTo("Answer 2");
        assertThat(list.get(2).path("by").asString()).isEqualTo("Alex");
        assertThat(list.get(2).path("model").asString()).isEqualTo("test:fixed");   // the run's model, provider:model
        assertThat(list.get(2).path("modelReported").asString()).isEqualTo("fake-model");
        // Kept with the run, apart from its state: asking never changes what the run does.
        assertThat(service.paths(run.runId).root().resolve("questions/0002.json")).exists();
        assertThat(service.status(run.runId).stages.get("requirements").status).isEqualTo(RunState.StageStatus.AWAITING_APPROVAL);

        assertThatThrownBy(() -> controller.ask(run.runId, new RunQuestionsController.Question("  ", "Alex")))
                .hasMessageContaining("empty");
        assertThatThrownBy(() -> controller.ask(run.runId,
                new RunQuestionsController.Question("x".repeat(RunQuestionsController.MAX_QUESTION_CHARS + 1), "Alex")))
                .hasMessageContaining("under");
        assertThatThrownBy(() -> controller.list("../etc")).hasMessageContaining("invalid run id");
        assertThat(controller.drain(10)).isTrue();
    }

    @Test
    void eventsBecomeOneReadableLineEach() {
        var e = com.acme.orchestrator.support.Json.MAPPER.readTree("""
                {"ts": "2026-12-24T22:02:19Z", "actor": "system", "action": "gate.exit_failed", "stage": "verify",
                 "details": {"failures": ["acceptance_verified: REQ-5"]}}
                """);
        assertThat(RunQuestionsController.eventLine(e))
                .isEqualTo("2026-12-24T22:02:19Z system gate.exit_failed [verify] {\"failures\":[\"acceptance_verified: REQ-5\"]}");
    }

    private static void waitAnswered(RunQuestionsController c, String runId, int n) throws InterruptedException {
        for (int i = 0; i < 1200; i++) {   // up to 30 s: the full suite can keep the machine busy
            var list = c.list(runId);
            if (list.size() >= n && !"pending".equals(list.get(n - 1).path("status").asString())) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("question " + n + " was not answered");
    }
}
