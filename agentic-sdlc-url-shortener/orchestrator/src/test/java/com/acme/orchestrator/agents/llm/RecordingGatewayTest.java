package com.acme.orchestrator.agents.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.agents.ActivityLog;
import com.acme.orchestrator.agents.Transcript;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** The transcript of a stage execution: what was asked, the reasoning summaries, tool calls, replies, errors. */
class RecordingGatewayTest {

    @TempDir
    Path run;

    record Answer(String verdict) {
    }

    /** A scripted model: answers with a summary of its reasoning; in a loop, calls the one tool, then finishes. */
    static final class Scripted implements LlmGateway {
        boolean fail;

        @Override
        public <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens) {
            if (fail) {
                throw new IllegalStateException("model unavailable");
            }
            return new Reply<>(schema.cast(new Answer("ok")), "claude-sonnet-5-5", 10, 5, "Weighed the two options.");
        }

        @Override
        public ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns, TurnListener listener) {
            listener.onThinking(1, "The test fails because the redirect target is wrong.");
            String result = tools.getFirst().handler().apply(Map.of("path", "src/Home.java", "content", "x".repeat(25_000)));
            listener.onTurn(1, "Fixing the redirect. Tool said: " + result);
            return new ToolLoop("Done.", "claude-sonnet-5-5", 100, 40, 2, 7, 3);
        }
    }

    private ActivityLog activity() {
        return ActivityLog.at(ActivityLog.file(run.resolve("activity"), "task-T1", 2));
    }

    private List<JsonNode> transcript() {
        return Transcript.read(Transcript.file(run.resolve("transcripts"), "task-T1", 2));
    }

    @Test
    void aRequestItsReasoningAndTheReplyAreRecordedNextToTheActivityFeed() {
        var gateway = new RecordingGateway(new Scripted(), "anthropic:claude-sonnet-5-5", activity());
        var reply = gateway.ask("ROLE PROMPT", "THE BRIEF", Answer.class, 1000);
        assertThat(reply.value().verdict()).isEqualTo("ok");

        List<JsonNode> t = transcript();
        assertThat(t).extracting(e -> e.path("kind").asString()).containsExactly("request", "thinking", "reply");
        assertThat(t.get(0).path("system").asString()).isEqualTo("ROLE PROMPT");
        assertThat(t.get(0).path("brief").asString()).isEqualTo("THE BRIEF");
        assertThat(t.get(0).path("replyShape").asString()).isEqualTo("Answer");
        assertThat(t.get(1).path("text").asString()).isEqualTo("Weighed the two options.");
        assertThat(t.get(2).path("text").asString()).contains("\"verdict\"", "ok");
        // The live feed shows the reasoning summary too.
        assertThat(ActivityLog.read(ActivityLog.file(run.resolve("activity"), "task-T1", 2), 10))
                .anyMatch(e -> e.kind().equals("thinking") && e.text().contains("Weighed"));
    }

    @Test
    void aToolLoopRecordsEachCallItsResultTheTurnsAndTheEndLongTextsCut() {
        List<String> seen = new ArrayList<>();
        var tool = new LlmGateway.Tool("write_file", "Writes", Map.of("path", "p", "content", "c"), List.of("path"),
                args -> "wrote " + args.get("path"));
        var gateway = new RecordingGateway(new Scripted(), "anthropic:claude-sonnet-5-5", activity());
        var loop = gateway.runTools("ROLE", "BRIEF", List.of(tool), 30, new LlmGateway.TurnListener() {
            @Override
            public void onTurn(int turn, String text) {
                seen.add("turn " + turn);
            }

            @Override
            public void onThinking(int turn, String summary) {
                seen.add("thinking " + turn);
            }
        });
        assertThat(loop.finalText()).isEqualTo("Done.");
        assertThat(seen).containsExactly("thinking 1", "turn 1"); // the agent's own listener still hears everything

        List<JsonNode> t = transcript();
        assertThat(t).extracting(e -> e.path("kind").asString())
                .containsExactly("request", "thinking", "tool_call", "tool_result", "turn", "done");
        assertThat(t.get(0).path("tools").get(0).asString()).isEqualTo("write_file");
        assertThat(t.get(2).path("args").path("path").asString()).isEqualTo("src/Home.java");
        assertThat(t.get(3).path("text").asString()).isEqualTo("wrote src/Home.java");
        assertThat(t.get(5).path("turns").asInt()).isEqualTo(2);
        assertThat(t.get(5).path("cacheReadTokens").asLong()).isEqualTo(7);
    }

    @Test
    void longTextsAreCutAndAFailureIsRecorded() {
        String huge = "y".repeat(Transcript.MAX_TEXT + 500);
        var gateway = new RecordingGateway(new Scripted(), "anthropic:claude-sonnet-5-5", activity());
        gateway.ask("s", huge, Answer.class, 10);
        String brief = transcript().getFirst().path("brief").asString();
        assertThat(brief).hasSizeLessThan(huge.length()).endsWith("[cut: " + huge.length() + " characters in all]");

        Scripted failing = new Scripted();
        failing.fail = true;
        var broken = new RecordingGateway(failing, "anthropic:claude-sonnet-5-5", activity());
        assertThatThrownBy(() -> broken.ask("s", "u", Answer.class, 10)).hasMessage("model unavailable");
        assertThat(transcript().getLast().path("kind").asString()).isEqualTo("error");
        assertThat(transcript().getLast().path("message").asString()).isEqualTo("model unavailable");
    }

    @Test
    void noActivityLogMeansNoTranscript() {
        assertThat(ActivityLog.NONE.transcript()).isSameAs(Transcript.NONE);
        Transcript.NONE.record("request", Map.of("x", "y")); // records nothing, never fails
    }
}
