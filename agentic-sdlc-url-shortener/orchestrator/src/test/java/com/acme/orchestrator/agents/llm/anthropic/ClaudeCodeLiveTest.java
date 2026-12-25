package com.acme.orchestrator.agents.llm.anthropic;

import com.acme.orchestrator.agents.llm.LlmGateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Against the real Claude Code program and the signed-in subscription: uses plan usage, so it runs only when
 * {@code CLAUDE_CODE_LIVE=1}. Checks what the scripted tests cannot: the program's flags, structured output,
 * and that it reaches the orchestrator's tools over the bridge with its own tools turned off.
 */
@EnabledIfEnvironmentVariable(named = "CLAUDE_CODE_LIVE", matches = "1")
class ClaudeCodeLiveTest {

    record Sum(int total, String working) {
    }

    private final ClaudeCodeGateway gateway = new ClaudeCodeGateway("claude-sonnet-5-5", "low", "", Duration.ofMinutes(5));

    @Test
    void structuredReplyHasTheRecordShape() {
        var reply = gateway.ask("You add numbers. \"Quotes\" and \\backslashes\\ must survive.",
                "Add 19 and 23.", Sum.class, 1000);
        assertThat(reply.value().total()).isEqualTo(42);
        assertThat(reply.model()).startsWith("claude-code:");
    }

    @Test
    void toolLoopUsesTheOrchestratorsToolsOnly() {
        List<String> calls = new ArrayList<>();
        var write = new LlmGateway.Tool("write_note", "Records a note.", Map.of("text", "the note"), List.of("text"),
                args -> {
                    calls.add(args.get("text"));
                    return "saved";
                });
        var loop = gateway.runTools("You record notes with the write_note tool, then say done.",
                "Record the note 'hello from the bridge' and then reply with the word done.", List.of(write), 6);
        assertThat(calls).containsExactly("hello from the bridge");
        assertThat(loop.finalText().toLowerCase()).contains("done");
        assertThat(loop.turns()).isBetween(2, 6);
    }
}
