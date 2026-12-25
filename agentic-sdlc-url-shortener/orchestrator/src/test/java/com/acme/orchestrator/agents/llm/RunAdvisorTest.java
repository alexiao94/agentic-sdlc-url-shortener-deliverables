package com.acme.orchestrator.agents.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import com.acme.orchestrator.support.Json;
import org.junit.jupiter.api.Test;

/** The run's advisor: what it is told about the run, and that its tools only read. */
class RunAdvisorTest {

    static final List<String> EVENTS = IntStream.rangeClosed(1, 40)
            .mapToObj(i -> "2026-12-24T22:" + String.format("%02d", i) + ":00Z system event-" + i + (i == 3 ? " [verify] gate.exit_failed" : ""))
            .toList();

    static final RunAdvisor.RunView PAUSED = new RunAdvisor.RunView(
            "Move the sign-in load test out of the default CI build",
            "PAUSED_FOR_APPROVAL: awaiting human decision on [requirements]",
            List.of("requirements: AWAITING_APPROVAL", "verify: FAILED, last error: REQ-5 unverified"),
            List.of(Json.MAPPER.readTree("""
                    {"stage": "requirements", "reasons": ["stage requires sign-off"],
                     "details": {"spec": {"requirements": [{"id": "REQ-5", "statement": "The docs stage writes a CHANGELOG entry"}]}}}
                    """)),
            EVENTS,
            Map.of("spec", Json.MAPPER.readTree("{\"title\": \"Load test\", \"requirements\": [{\"id\": \"REQ-5\"}]}"),
                    "plan", Json.MAPPER.readTree("{\"tasks\": []}")),
            Map.of("src/test/java/WebLoginLatencyIT.java", "class WebLoginLatencyIT {\n  // p95 < 500 ms\n}\n",
                    "pom.xml", "<project/>\n"),
            "writeScopes:\n  implementer: [\"src/**\"]\n",
            List.of(new RunAdvisor.Exchange("What is REQ-5?", "A changelog requirement.")));

    @Test
    void theModelSeesWhereTheRunStandsTheWaitingCheckpointTheLatestEventsAndTheConversation() {
        String brief = RunAdvisor.brief(PAUSED, "Can REQ-5 be tested?");
        assertThat(brief).contains("Move the sign-in load test", "PAUSED_FOR_APPROVAL", "- verify: FAILED, last error",
                "Checkpoint waiting for a decision: requirements", "stage requires sign-off",
                "The docs stage writes a CHANGELOG entry", "writeScopes", "Q: What is REQ-5?",
                "A: A changelog requirement.", "# The question\nCan REQ-5 be tested?");
        // Only the latest events go in the brief; the rest are a tool call away.
        assertThat(brief).contains("Latest events (25 of 40", "event-40", "event-16").doesNotContain("event-15\n");
        String artifactsLine = brief.lines().dropWhile(l -> !l.startsWith("# Artifacts you can read")).skip(1).findFirst().orElse("");
        assertThat(artifactsLine.split(", ")).containsExactlyInAnyOrder("spec", "plan");
        // It is told how decisions and the verify gate work, so it can explain what happened and what a choice leads to.
        assertThat(RunAdvisor.SYSTEM).contains("Approve", "Reject", "Amend", "TST-001", "do not")
                .contains("working, paused at a checkpoint, stopped or finished");
    }

    @Test
    void aRunWithNothingWaitingSaysSo() {
        var working = new RunAdvisor.RunView("Build it", "RUNNING", List.of("implement: RUNNING"), List.of(), List.of(),
                Map.of(), Map.of(), "", List.of());
        assertThat(RunAdvisor.brief(working, "What is it doing?"))
                .contains("RUNNING", "None at the time of reading").doesNotContain("The conversation so far");
    }

    @Test
    void itCanOnlyReadArtifactsEventsAndTheWorkspace() {
        List<String> names = RunAdvisor.tools(PAUSED).stream().map(LlmGateway.Tool::name).toList();
        assertThat(names).containsExactlyInAnyOrder("read_artifact", "read_events", "list_files", "read_file", "search");

        assertThat(RunAdvisor.readArtifact(PAUSED, "spec")).contains("\"title\" : \"Load test\"");
        assertThat(RunAdvisor.readArtifact(PAUSED, "design")).startsWith("ERROR").contains("spec", "plan");
        assertThat(RunAdvisor.readEvents(PAUSED, "GATE.EXIT_FAILED", null)).isEqualTo(EVENTS.get(2));
        assertThat(RunAdvisor.readEvents(PAUSED, "", "2")).isEqualTo("(38 earlier matching events not shown)\n"
                + EVENTS.get(38) + "\n" + EVENTS.get(39));
        assertThat(RunAdvisor.readEvents(PAUSED, "nothing like this", null)).isEqualTo("(no matching events)");
        // A count that is not a number falls back to the default (60), so all 11 matches come back.
        assertThat(RunAdvisor.readEvents(PAUSED, " event-1", "lots").lines().count()).isEqualTo(11);
        assertThat(RunAdvisor.readFile(PAUSED, "./src/test/java/WebLoginLatencyIT.java")).contains("p95 < 500 ms");
        assertThat(RunAdvisor.readFile(PAUSED, "../secrets.txt")).startsWith("ERROR");
        assertThat(RunAdvisor.search(PAUSED, "p95", "src/")).isEqualTo("src/test/java/WebLoginLatencyIT.java:2: // p95 < 500 ms");
        assertThat(RunAdvisor.search(PAUSED, "(", "")).startsWith("ERROR");
        assertThat(RunAdvisor.listFiles(PAUSED, "src/")).contains("WebLoginLatencyIT.java").doesNotContain("pom.xml");
    }

    @Test
    void theAnswerIsTheModelsLastTextAfterItsToolCalls() {
        List<String> seen = new ArrayList<>();
        LlmGateway llm = new LlmGateway() {
            @Override
            public <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns) {
                seen.add(tools.stream().filter(t -> t.name().equals("read_artifact")).findFirst().orElseThrow()
                        .handler().apply(Map.of("name", "spec")));
                return new ToolLoop("  No: tests may not read docs/.  ", "fake-model", 900, 120, 2);
            }
        };
        RunAdvisor.Answer a = RunAdvisor.answer(llm, PAUSED, "Can REQ-5 be tested?");
        assertThat(seen.getFirst()).contains("REQ-5");
        assertThat(a.text()).isEqualTo("No: tests may not read docs/.");
        assertThat(a.model()).isEqualTo("fake-model");
        assertThat(a.turns()).isEqualTo(2);
    }
}
