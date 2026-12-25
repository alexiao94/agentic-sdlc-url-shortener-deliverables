package com.acme.orchestrator.agents.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.engine.ContextStore;
import com.acme.orchestrator.model.ScenarioSpec;
import com.acme.orchestrator.support.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Choosing a model per agent role, from allowed providers only. */
class ModelRouterTest {

    @TempDir
    Path tmp;

    AgentContext ctx(Map<String, String> settings) {
        var scenario = new ScenarioSpec("t", "t", "t", "r", "empty", null, null, List.of(), null, Json.object(), tmp);
        return new AgentContext("r", "s", 1, 1, scenario, Map.of(), ContextStore.open(tmp.resolve("c.json")), List.of(),
                tmp, settings);
    }

    @Test
    void theClaudeSubscriptionIsOffUnlessPolicyTurnsItOn() throws Exception {
        // Shipped configuration: the provider list leaves claude-code out (a hosted deployment needs
        // Anthropic's authorization for subscription sign-in); one setting turns it on locally.
        String yml = new String(getClass().getResourceAsStream("/application.yml").readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
        assertThat(yml).contains("allowed-providers: ${ORCHESTRATOR_ALLOWED_PROVIDERS:anthropic,github,ollama}");
        assertThat(ModelRouter.DEFAULT_PROVIDERS).doesNotContain("claude-code");

        var off = new ModelRouter(Map.of(), "anthropic:claude-sonnet-5-5", List.of(""), r -> null);
        assertThat(off.allowedProviders()).isEqualTo(ModelRouter.DEFAULT_PROVIDERS); // blank means the default, not none
        assertThatThrownBy(() -> off.validate(Map.of("implementer", "claude-code:claude-sonnet-5-5")))
                .hasMessageContaining("not allowed by policy");

        var on = new ModelRouter(Map.of(), "anthropic:claude-sonnet-5-5",
                List.of("anthropic", "claude-code", "github", "ollama"), r -> null);
        assertThat(on.validate(Map.of("implementer", "claude-code:claude-sonnet-5-5")))
                .containsEntry("implementer", "claude-code:claude-sonnet-5-5");
    }

    @Test
    void eachRoleUsesItsDefaultUnlessTheRunChoseAnotherModel() {
        var router = new ModelRouter(Map.of("implementer", "github:openai/gpt-4.1"), "anthropic:claude-opus-5-5",
                List.of("anthropic", "github"), ref -> null);
        assertThat(router.defaults()).containsEntry("architect", "anthropic:claude-opus-5-5")
                .containsEntry("implementer", "github:openai/gpt-4.1");
        assertThat(router.resolve("architect", ctx(Map.of())).toString()).isEqualTo("anthropic:claude-opus-5-5");
        // A run's choice reaches the agent through its settings.
        var chosen = router.resolve("architect", ctx(Map.of(ModelRouter.SETTING_PREFIX + "architect", "github:openai/gpt-4.1")));
        assertThat(chosen.provider()).isEqualTo("github");
        assertThat(chosen.model()).isEqualTo("openai/gpt-4.1"); // the model id may itself contain '/'
    }

    @Test
    void anOllamaModelNameKeepsItsTagAndCanBeTheDefaultForEveryRole() {
        var ref = ModelRouter.ModelRef.parse("ollama:qwen2.5-coder:32b");
        assertThat(ref.provider()).isEqualTo("ollama");
        assertThat(ref.model()).isEqualTo("qwen2.5-coder:32b"); // only the first ':' separates the provider
        var local = new ModelRouter(Map.of(), "ollama:qwen2.5-coder:32b", List.of("anthropic", "ollama"), r -> null);
        assertThat(local.defaults().values()).containsOnly("ollama:qwen2.5-coder:32b");
        assertThat(local.localModels()).isEmpty(); // only the Spring-built router asks the server what it has
    }

    @Test
    void providersOffTheAllowlistAreRefusedBeforeAnythingIsSent() {
        var router = new ModelRouter(Map.of(), "anthropic:claude-opus-5-5", List.of("anthropic"), ref -> null);
        assertThatThrownBy(() -> router.validate(Map.of("implementer", "github:openai/gpt-4.1")))
                .hasMessageContaining("not allowed by policy");
        assertThatThrownBy(() -> router.gateway(ModelRouter.ModelRef.parse("github:openai/gpt-4.1")))
                .hasMessageContaining("not allowed by policy");
        assertThatThrownBy(() -> new ModelRouter(Map.of("planner", "github:x"), "anthropic:claude-opus-5-5",
                List.of("anthropic"), ref -> null)).hasMessageContaining("not allowed"); // a bad default fails at startup
        assertThatThrownBy(() -> router.validate(Map.of("implementer", "gpt-4.1"))).hasMessageContaining("provider:model");
        assertThat(router.validate(Map.of("implementer", " ANTHROPIC:claude-opus-5-5 ", "planner", "")))
                .containsExactly(Map.entry("implementer", "anthropic:claude-opus-5-5"));
    }

    @Test
    void oneGatewayIsCreatedPerModelAndReused() {
        var created = new java.util.concurrent.atomic.AtomicInteger();
        var router = new ModelRouter(Map.of(), "anthropic:claude-opus-5-5", List.of("anthropic"), ref -> {
            created.incrementAndGet();
            return new LlmGateway() {
                @Override
                public <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens) {
                    return null;
                }
            };
        });
        var ref = router.resolve("planner", ctx(Map.of()));
        assertThat(router.gateway(ref)).isSameAs(router.gateway(ref));
        assertThat(created.get()).isEqualTo(1);
    }
}
