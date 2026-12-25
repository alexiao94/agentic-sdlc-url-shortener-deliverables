package com.acme.orchestrator.agents.llm.anthropic;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.orchestrator.agents.llm.LlmGateway;
import com.acme.orchestrator.agents.llm.Schemas;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The Claude API requests, built without calling the API. */
class ClaudeGatewayTest {

    /**
     * Guard: the Claude SDK derives each schema with victools 4.x; a library needing victools 5.x (Spring AI 2.x
     * did) replaces it on the classpath and breaks this at run time. Building the requests here catches that.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(classes = {Schemas.Spec.class, Schemas.Design.class, Schemas.Plan.class})
    void claudeStructuredOutputSchemasBuildWithTheLibrariesOnTheClasspath(Class<?> schema) {
        var params = ClaudeGateway.structuredParams("claude-opus-5-5", "system", "user", schema, 1000);
        assertThat(params.rawParams().toString()).contains("json_schema");
    }

    @Test
    void currentModelsAreAskedForReasoningSummariesOlderOnesAreLeftAsTheyWere() {
        var tool = new LlmGateway.Tool("read_file", "Read", Map.of("path", "Path"), List.of("path"), a -> "");
        var loop = ClaudeGateway.loopParams("claude-sonnet-5-5", "medium", "system", "user", List.of(tool));
        assertThat(loop.thinking()).hasValueSatisfying(t -> assertThat(t.toString()).contains("adaptive", "summarized"));
        var ask = ClaudeGateway.structuredParams("claude-opus-5-5", "system", "user", Schemas.Plan.class, 1000);
        assertThat(ask.rawParams().thinking()).hasValueSatisfying(t -> assertThat(t.toString()).contains("summarized"));
        // Models without adaptive thinking get no setting (they would reject it).
        assertThat(ClaudeGateway.summarizedThinking("claude-haiku-4-5")).isEmpty();
        assertThat(ClaudeGateway.summarizedThinking("claude-sonnet-4-5")).isEmpty();
        assertThat(ClaudeGateway.summarizedThinking("claude-sonnet-4-6")).isPresent();
    }

    @Test
    void claudeAgentLoopsUsePromptCaching() {
        var tool = new LlmGateway.Tool("read_file", "Read", Map.of("path", "Path"), List.of("path"), a -> "");
        var params = ClaudeGateway.loopParams("claude-opus-5-5", "medium", "system", "user", List.of(tool));
        assertThat(params.cacheControl()).isPresent();
    }
}