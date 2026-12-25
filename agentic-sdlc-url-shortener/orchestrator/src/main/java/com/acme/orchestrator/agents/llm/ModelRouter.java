package com.acme.orchestrator.agents.llm;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.llm.anthropic.ClaudeCodeGateway;
import com.acme.orchestrator.agents.llm.anthropic.ClaudeGateway;
import com.acme.orchestrator.agents.llm.openai.OpenAiCompatibleGateway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Which model each agent role uses, from which provider.
 *
 * <p>A model is written {@code provider:model}, e.g. {@code anthropic:claude-opus-5-5} or
 * {@code github:openai/gpt-4.1} (GitHub Models) or {@code ollama:qwen2.5-coder:32b} (a local Ollama server:
 * offline, nothing leaves the machine) or {@code claude-code:claude-sonnet-5-5} (Claude through the Claude Code
 * program signed in to a Claude subscription, for personal use). Defaults per role come from {@code orchestrator.models};
 * a run can override any role ({@code RunState.models}, passed to agents as settings {@code model.<role>}).
 * Only providers on {@code orchestrator.policy.allowed-providers} may be used: sending code to an AI vendor
 * is a data-handling decision, so the list is organisation policy, like the dependency allowlist.
 */
@Component
public class ModelRouter {

    /** The roles that use a model. */
    public static final List<String> ROLES = PromptLibrary.ROLES;
    /** Settings key under which a run's choice for a role reaches the agent. */
    public static final String SETTING_PREFIX = "model.";
    /**
     * Providers allowed when policy names none. Not claude-code: a Claude subscription is for one person on their
     * own machine, and a hosted deployment needs Anthropic's authorization to use it, so it is opt-in.
     */
    static final List<String> DEFAULT_PROVIDERS = List.of("anthropic", "github", "ollama");

    /** A provider and a model id. */
    public record ModelRef(String provider, String model) {
        public static ModelRef parse(String text) {
            if (text == null || text.isBlank() || text.indexOf(':') < 1 || text.indexOf(':') == text.length() - 1) {
                throw new IllegalArgumentException("model must be written provider:model, e.g. anthropic:claude-opus-5-5 "
                        + ", github:openai/gpt-4.1 or ollama:qwen2.5-coder:32b (got '" + text + "')");
            }
            int i = text.indexOf(':');
            return new ModelRef(text.substring(0, i).strip().toLowerCase(), text.substring(i + 1).strip());
        }

        @Override
        public String toString() {
            return provider + ":" + model;
        }
    }

    private final Map<String, ModelRef> defaults = new LinkedHashMap<>();
    private final List<String> allowedProviders;
    private final Function<ModelRef, LlmGateway> factory;
    private final Map<ModelRef, LlmGateway> gateways = new ConcurrentHashMap<>();
    private java.util.function.Supplier<List<String>> localModels = List::of;

    public ModelRouter(Map<String, String> defaults, String fallback, List<String> allowedProviders,
                       Function<ModelRef, LlmGateway> factory) {
        ModelRef base = ModelRef.parse(fallback);
        ROLES.forEach(r -> this.defaults.put(r, defaults.containsKey(r) ? ModelRef.parse(defaults.get(r)) : base));
        List<String> allowed = allowedProviders.stream().map(p -> p.strip().toLowerCase()).filter(p -> !p.isEmpty()).toList();
        // An empty setting (e.g. ORCHESTRATOR_ALLOWED_PROVIDERS= left blank) means the default list, never "none".
        this.allowedProviders = allowed.isEmpty() ? DEFAULT_PROVIDERS : allowed;
        this.factory = factory;
        this.defaults.values().forEach(this::checkAllowed);
    }

    /**
     * @param defaultModel {@code provider:model} for every role not set in {@code orchestrator.models}, e.g.
     *                     {@code ollama:qwen2.5-coder:32b} to run fully local; empty means
     *                     {@code anthropic:<llm.model>}
     */
    @Autowired
    public ModelRouter(Environment env, @Value("${orchestrator.llm.model:claude-opus-5-5}") String claudeModel,
                       @Value("${orchestrator.llm.effort:medium}") String effort,
                       @Value("${orchestrator.llm.default-model:}") String defaultModel,
                       @Value("${orchestrator.providers.github.base-url:https://models.github.ai/inference}") String githubUrl,
                       @Value("${orchestrator.providers.ollama.base-url:http://localhost:11434/v1}") String ollamaUrl,
                       @Value("${orchestrator.providers.ollama.timeout:30m}") java.time.Duration ollamaTimeout,
                       @Value("${orchestrator.providers.claude-code.command:}") String claudeCodeCommand,
                       @Value("${orchestrator.providers.claude-code.timeout:60m}") java.time.Duration claudeCodeTimeout) {
        this(Binder.get(env).bind("orchestrator.models", Bindable.mapOf(String.class, String.class)).orElse(Map.of()),
                defaultModel == null || defaultModel.isBlank() ? "anthropic:" + claudeModel : defaultModel.strip(),
                Binder.get(env).bind("orchestrator.policy.allowed-providers", Bindable.listOf(String.class))
                        .orElse(DEFAULT_PROVIDERS),
                ref -> switch (ref.provider()) {
                    case "anthropic" -> new ClaudeGateway(ref.model(), effort);
                    case "github" -> OpenAiCompatibleGateway.github(ref.model(), githubUrl);
                    case "ollama" -> OpenAiCompatibleGateway.ollama(ref.model(), ollamaUrl, ollamaTimeout);
                    case ClaudeCodeGateway.PROVIDER -> new ClaudeCodeGateway(ref.model(), effort, claudeCodeCommand, claudeCodeTimeout);
                    default -> throw new IllegalArgumentException("unknown model provider '" + ref.provider()
                            + "': use anthropic, claude-code, github or ollama");
                });
        if (allowedProviders.contains("ollama")) {
            localModels = () -> OpenAiCompatibleGateway.listModels(ollamaUrl, java.time.Duration.ofSeconds(2)).stream()
                    .map(m -> "ollama:" + m).toList();
        }
    }

    /** A router that sends every role to {@code gateway} (tests and scripted runs). */
    public static ModelRouter fixed(LlmGateway gateway) {
        return new ModelRouter(Map.of(), "test:fixed", List.of("test"), ref -> gateway);
    }

    /** The model this run uses for {@code role}: the run's choice if it made one, else the default. */
    public ModelRef resolve(String role, AgentContext ctx) {
        String chosen = ctx == null || ctx.settings() == null ? null : ctx.settings().get(SETTING_PREFIX + role);
        ModelRef ref = chosen == null || chosen.isBlank() ? defaults.get(role) : ModelRef.parse(chosen);
        if (ref == null) {
            throw new IllegalArgumentException("no model configured for role '" + role + "'");
        }
        return ref;
    }

    /**
     * The gateway for {@code ref}, recording the exchange in the stage execution's transcript
     * ({@code runs/<id>/transcripts/}). What live agents use.
     */
    public LlmGateway gateway(ModelRef ref, AgentContext ctx) {
        LlmGateway inner = gateway(ref);
        return ctx == null || ctx.activity() == null ? inner
                : new RecordingGateway(inner, ref.toString(), ctx.activity());
    }

    public LlmGateway gateway(ModelRef ref) {
        checkAllowed(ref);
        return gateways.computeIfAbsent(ref, factory);
    }

    /** Checks a run's choices before it starts: known roles, well-formed, allowed providers. */
    public Map<String, String> validate(Map<String, String> choices) {
        Map<String, String> out = new LinkedHashMap<>();
        if (choices == null) {
            return out;
        }
        choices.forEach((role, text) -> {
            if (text == null || text.isBlank()) {
                return;
            }
            if (!ROLES.contains(role)) {
                throw new IllegalArgumentException("unknown agent role '" + role + "': one of " + ROLES);
            }
            ModelRef ref = ModelRef.parse(text);
            checkAllowed(ref);
            out.put(role, ref.toString());
        });
        return out;
    }

    public Map<String, String> defaults() {
        Map<String, String> out = new LinkedHashMap<>();
        defaults.forEach((role, ref) -> out.put(role, ref.toString()));
        return out;
    }

    public List<String> allowedProviders() {
        return allowedProviders;
    }

    /** Models installed on the local Ollama server, as {@code ollama:<name>}; empty if it is not running. */
    public List<String> localModels() {
        return localModels.get();
    }

    private void checkAllowed(ModelRef ref) {
        if (!allowedProviders.contains(ref.provider())) {
            throw new IllegalArgumentException("model provider '" + ref.provider() + "' is not allowed by policy "
                    + "(orchestrator.policy.allowed-providers: " + allowedProviders + ")");
        }
    }
}
