package com.acme.orchestrator.agents.llm.anthropic;

import com.acme.orchestrator.agents.llm.LlmGateway;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.helpers.BetaMessageAccumulator;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.anthropic.models.beta.messages.StructuredMessageCreateParams;
import java.util.Map;

/**
 * Claude (provider {@code anthropic}), through the Anthropic Java SDK; one instance per model, created by
 * {@link ModelRouter}.
 *
 * <ul>
 *   <li>Structured outputs: the reply is constrained to the JSON schema derived from a Java record, so
 *       agents never parse free text.</li>
 *   <li>Streaming: implementation replies (whole files) are long; streaming avoids HTTP timeouts.</li>
 *   <li>Server-side refusal fallback is enabled; a final refusal or a truncated reply fails the attempt,
 *       which the coordinator retries or hands to the stage's fallback agent.</li>
 *   <li>Credentials come from the environment ({@code ANTHROPIC_API_KEY} or an {@code ant auth login}
 *       profile), never from scenario files.</li>
 * </ul>
 */
public class ClaudeGateway implements LlmGateway {

    /** Per model turn in an agent loop; thinking counts against it. */
    static final long TOOL_TURN_MAX_TOKENS = 32_000;

    private final String model;
    private final String effort;
    private volatile AnthropicClient client;

    /** Created by {@link ModelRouter} for each Claude model a run uses. */
    public ClaudeGateway(String model, String effort) {
        this.model = model;
        this.effort = effort;
    }

    /**
     * Agent loop on the SDK's tool runner. Tools run in this process, so each handler (for example a file
     * write) can apply the orchestrator's guardrails before anything happens. Every turn is checked for a
     * refusal, which ends the loop with the reported category.
     */
    @Override
    public ToolLoop runTools(String system, String user, java.util.List<Tool> tools, int maxTurns) {
        return runTools(system, user, tools, maxTurns, TurnListener.NONE);
    }

    @Override
    public ToolLoop runTools(String system, String user, java.util.List<Tool> tools, int maxTurns, TurnListener listener) {
        try {
            return loop(system, user, tools, maxTurns, listener);
        } catch (RuntimeException e) {
            throw unavailableOr(e);
        }
    }

    /**
     * The loop's first request. Top-level prompt caching: every turn re-sends the system prompt, tools and the
     * conversation so far, so each turn reads the earlier prefix from the cache instead of paying for it again.
     */
    static MessageCreateParams loopParams(String model, String effort, String system, String user, java.util.List<Tool> tools) {
        MessageCreateParams.Builder params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(TOOL_TURN_MAX_TOKENS)
                .system(system)
                .addUserMessage(user)
                .cacheControl(com.anthropic.models.beta.messages.BetaCacheControlEphemeral.builder().build())
                .fallbacksDefault()
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .outputConfig(com.anthropic.models.beta.messages.BetaOutputConfig.builder()
                        .effort(com.anthropic.models.beta.messages.BetaOutputConfig.Effort.of(effort)).build());
        summarizedThinking(model).ifPresent(params::thinking);
        tools.forEach(t -> params.addTool(runnable(t)));
        return params.build();
    }

    private ToolLoop loop(String system, String user, java.util.List<Tool> tools, int maxTurns, TurnListener listener) {
        var runner = client().beta().messages().toolRunner(com.anthropic.models.beta.messages.ToolRunnerCreateParams
                .builder().initialMessageParams(loopParams(model, effort, system, user, tools)).maxIterations(maxTurns).build());
        long in = 0;
        long out = 0;
        long cacheRead = 0;
        long cacheWrite = 0;
        int turns = 0;
        String lastText = "";
        String served = model;
        java.util.Optional<BetaStopReason> lastStop = java.util.Optional.empty();
        for (var message : runner) {
            turns++;
            in += message.usage().inputTokens();
            out += message.usage().outputTokens();
            cacheRead += message.usage().cacheReadInputTokens().orElse(0L);
            cacheWrite += message.usage().cacheCreationInputTokens().orElse(0L);
            served = message.model().asString();
            lastStop = message.stopReason();
            if (lastStop.filter(BetaStopReason.REFUSAL::equals).isPresent()) {
                Map<String, String> details = refusalDetails(message);
                details.put("turn", String.valueOf(turns));
                details.put("loopInputTokens", String.valueOf(in));
                details.put("loopOutputTokens", String.valueOf(out));
                throw new com.acme.orchestrator.agents.ModelRefusedException(details);
            }
            if (lastStop.filter(BetaStopReason.MAX_TOKENS::equals).isPresent()) {
                throw new IllegalStateException("model turn " + turns + " truncated at " + TOOL_TURN_MAX_TOKENS + " tokens");
            }
            String thought = message.content().stream().flatMap(b -> b.thinking().stream()).map(t -> t.thinking())
                    .filter(t -> !t.isBlank()).collect(java.util.stream.Collectors.joining("\n"));
            if (!thought.isBlank()) {
                listener.onThinking(turns, thought);
            }
            String text = message.content().stream().flatMap(b -> b.text().stream()).map(t -> t.text())
                    .collect(java.util.stream.Collectors.joining("\n"));
            if (!text.isBlank()) {
                lastText = text;
            }
            listener.onTurn(turns, text);
        }
        if (lastStop.filter(BetaStopReason.TOOL_USE::equals).isPresent()) {
            throw new IllegalStateException("agent loop stopped: turn budget of " + maxTurns + " exhausted (in=" + in
                    + " out=" + out + ")");
        }
        return new ToolLoop(lastText, served, in, out, turns, cacheRead, cacheWrite);
    }

    /** Provider-side problems (no credit, bad key, overload) pause the run; anything else stays as it is. */
    static RuntimeException unavailableOr(RuntimeException e) {
        return e instanceof com.acme.orchestrator.agents.AgentUnavailableException
                || !com.acme.orchestrator.agents.ProviderUnavailableException.isProviderSide(e) ? e
                : new com.acme.orchestrator.agents.ProviderUnavailableException("Claude (anthropic)", e);
    }

    /** All parameters are strings; the handler gets them by name. A handler failure is reported to the model. */
    private static com.anthropic.helpers.BetaRunnableTool runnable(Tool t) {
        var props = com.anthropic.models.beta.messages.BetaTool.InputSchema.Properties.builder();
        t.parameters().forEach((name, description) -> props.putAdditionalProperty(name,
                com.anthropic.core.JsonValue.from(Map.of("type", "string", "description", description))));
        var definition = com.anthropic.models.beta.messages.BetaTool.builder()
                .name(t.name())
                .description(t.description())
                .inputSchema(com.anthropic.models.beta.messages.BetaTool.InputSchema.builder()
                        .properties(props.build()).required(t.required()).build())
                .build();
        return com.anthropic.helpers.BetaRunnableTool.of(definition, json -> {
            String result;
            try {
                Map<String, String> args = new java.util.LinkedHashMap<>();
                com.acme.orchestrator.support.Json.MAPPER.readTree(json).properties()
                        .forEach(e -> args.put(e.getKey(), e.getValue().isString() ? e.getValue().asString()
                                : e.getValue().toString()));
                result = t.handler().apply(args);
            } catch (RuntimeException e) {
                result = "ERROR: " + e.getMessage();
            }
            return com.anthropic.models.beta.messages.BetaToolResultBlockParam.Content.ofString(result);
        });
    }

    /** What the API reported about a decline: category, explanation, retry hint, model and tokens billed. */
    private static Map<String, String> refusalDetails(com.anthropic.models.beta.messages.BetaMessage message) {
        Map<String, String> details = new java.util.LinkedHashMap<>();
        message.stopDetails().ifPresent(d -> {
            d.category().ifPresent(c -> details.put("category", c.toString()));
            d.explanation().ifPresent(e -> details.put("explanation", e));
            d.recommendedModel().ifPresent(m -> details.put("recommendedModel", m));
        });
        details.putIfAbsent("category", "not reported");
        details.put("model", message.model().asString());
        details.put("inputTokens", String.valueOf(message.usage().inputTokens()));
        details.put("outputTokens", String.valueOf(message.usage().outputTokens()));
        message.usage().iterations().ifPresent(it -> details.put("iterations", it.toString()));
        return details;
    }

    /**
     * The structured-output request. Building it derives the JSON schema from {@code schema}, so it is
     * exercised in tests: a dependency change that breaks schema generation fails the build, not a live run.
     */
    static <T> StructuredMessageCreateParams<T> structuredParams(String model, String system, String user,
                                                                 Class<T> schema, long maxTokens) {
        MessageCreateParams.Builder params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(maxTokens)
                .system(system)
                .addUserMessage(user)
                .fallbacksDefault()
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01);
        summarizedThinking(model).ifPresent(params::thinking);
        return params.outputConfig(schema).build();
    }

    /**
     * Adaptive thinking with summaries, so people can follow the model's reasoning in the console and the
     * transcript (the raw reasoning is never returned). Thinking happens and is billed the same either way;
     * the summary is a little extra output. Older models that do not take adaptive thinking get no setting.
     */
    static java.util.Optional<com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive> summarizedThinking(String model) {
        if (model == null || model.matches("claude-(3|haiku-4|sonnet-4-[0-5]|opus-4-[0-5])\\b.*")) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive.builder()
                .display(com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive.Display.SUMMARIZED).build());
    }

    @Override
    public <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens) {
        try {
            return structured(system, user, schema, maxTokens);
        } catch (RuntimeException e) {
            throw unavailableOr(e);
        }
    }

    private <T> Reply<T> structured(String system, String user, Class<T> schema, long maxTokens) {
        StructuredMessageCreateParams<T> params = structuredParams(model, system, user, schema, maxTokens);
        BetaMessageAccumulator accumulator = BetaMessageAccumulator.create();
        try (StreamResponse<BetaRawMessageStreamEvent> stream = client().beta().messages().createStreaming(params)) {
            stream.stream().forEach(accumulator::accumulate);
        }
        var message = accumulator.message(schema);
        var stop = message.stopReason();
        if (stop.filter(BetaStopReason.REFUSAL::equals).isPresent()) {
            // Mid-stream declines bill the input and the output streamed so far; record what the API says.
            throw new com.acme.orchestrator.agents.ModelRefusedException(refusalDetails(message.rawMessage()));
        }
        if (stop.filter(BetaStopReason.MAX_TOKENS::equals).isPresent()) {
            throw new IllegalStateException("model reply truncated at " + maxTokens + " tokens");
        }
        T value = message.content().stream().flatMap(b -> b.text().stream()).map(t -> t.text()).findFirst()
                .orElseThrow(() -> new IllegalStateException("model reply had no structured content"));
        String thought = message.rawMessage().content().stream().flatMap(b -> b.thinking().stream()).map(t -> t.thinking())
                .filter(t -> !t.isBlank()).collect(java.util.stream.Collectors.joining("\n"));
        return new Reply<>(value, message.model().asString(), message.usage().inputTokens(),
                message.usage().outputTokens(), thought);
    }

    /**
     * Credentials the SDK would use: API key or token in the environment, or an {@code ant auth login}
     * profile. Checked first so a run without credentials falls back at once instead of sending the
     * codebase in a request that can only be rejected.
     */
    static boolean credentialsConfigured() {
        if (notBlank(System.getenv("ANTHROPIC_API_KEY")) || notBlank(System.getenv("ANTHROPIC_AUTH_TOKEN"))
                || notBlank(System.getenv("ANTHROPIC_PROFILE"))) {
            return true;
        }
        String xdg = System.getenv("XDG_CONFIG_HOME");
        java.nio.file.Path config = xdg != null && !xdg.isBlank() ? java.nio.file.Path.of(xdg)
                : java.nio.file.Path.of(System.getProperty("user.home"), ".config");
        return java.nio.file.Files.isDirectory(config.resolve("anthropic"));
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private AnthropicClient client() {
        if (!credentialsConfigured()) {
            throw new com.acme.orchestrator.agents.AgentUnavailableException("no Claude credentials: run `ant auth login` or set ANTHROPIC_API_KEY");
        }
        if (client == null) {
            synchronized (this) {
                if (client == null) {
                    client = AnthropicOkHttpClient.fromEnv();
                }
            }
        }
        return client;
    }
}
