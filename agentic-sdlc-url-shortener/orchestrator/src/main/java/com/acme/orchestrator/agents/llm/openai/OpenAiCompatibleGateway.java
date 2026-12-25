package com.acme.orchestrator.agents.llm.openai;

import com.acme.orchestrator.agents.llm.LlmGateway;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.agents.AgentUnavailableException;
import com.acme.orchestrator.agents.ModelRefusedException;
import com.acme.orchestrator.agents.ProviderUnavailableException;
import com.acme.orchestrator.support.Json;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonSchemaLocalValidation;
import com.openai.core.JsonValue;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionMessage;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;

/**
 * A model behind an OpenAI-compatible chat completions API, through the OpenAI Java SDK. Two providers use it:
 * <ul>
 *   <li>{@code github}: GitHub Models ({@code https://models.github.ai/inference}), models named as in GitHub's
 *       catalog (e.g. {@code openai/gpt-4.1}); the token is a GitHub token with {@code models: read}
 *       ({@code GITHUB_MODELS_TOKEN}, or {@code GITHUB_TOKEN}).</li>
 *   <li>{@code ollama}: a local Ollama server ({@code http://localhost:11434/v1}), models named as Ollama
 *       names them (e.g. {@code qwen2.5-coder:32b}). No token and no network: the code never leaves the
 *       machine. Local models are slower, so the request timeout is longer.</li>
 * </ul>
 *
 * <p>Same contract as the Claude gateway. Structured replies use the API's JSON-schema response format,
 * derived from the schema record. The agent loop is driven here: each model turn is one chat completion,
 * tool calls run in-process through the orchestrator's own handlers (so every write still passes the
 * policy engine first), and the turn budget is counted here. A reply the provider filtered, or the model
 * refused, becomes a {@link ModelRefusedException}; a truncated reply fails the attempt.
 */
public final class OpenAiCompatibleGateway implements LlmGateway {

    /** Where the API is and how to reach it. {@code tokenHint} is null when the endpoint needs no token. */
    record Endpoint(String provider, String label, String baseUrl, String token, String tokenHint, Duration timeout) {
    }

    private final Endpoint endpoint;
    private final String modelId;
    private volatile OpenAIClient client;

    OpenAiCompatibleGateway(Endpoint endpoint, String modelId) {
        this.endpoint = endpoint;
        this.modelId = modelId;
    }

    /** GitHub Models, with the token from the environment; a missing token makes the agent unavailable. */
    public static OpenAiCompatibleGateway github(String modelId, String baseUrl) {
        String token = System.getenv("GITHUB_MODELS_TOKEN");
        if (token == null || token.isBlank()) {
            token = System.getenv("GITHUB_TOKEN");
        }
        return new OpenAiCompatibleGateway(new Endpoint("github", "GitHub Models", baseUrl, token,
                "set GITHUB_MODELS_TOKEN (a GitHub token with the models: read permission)", Duration.ofMinutes(10)), modelId);
    }

    /** A local Ollama server. It ignores the API key, but the SDK wants one. */
    public static OpenAiCompatibleGateway ollama(String modelId, String baseUrl, Duration timeout) {
        return new OpenAiCompatibleGateway(new Endpoint("ollama", "Ollama", baseUrl, "ollama", null, timeout), modelId);
    }

    /**
     * The models an OpenAI-compatible server says it has ({@code GET /models}); for Ollama, the models pulled
     * locally. Empty if the server is not running or does not answer within {@code timeout}.
     */
    public static List<String> listModels(String baseUrl, Duration timeout) {
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(timeout).build();
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(stripSlash(baseUrl) + "/models"))
                    .timeout(timeout).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return List.of();
            }
            List<String> ids = new ArrayList<>();
            Json.MAPPER.readTree(response.body()).path("data").forEach(m -> {
                String id = m.path("id").asString("");
                if (!id.isBlank()) {
                    ids.add(id);
                }
            });
            return ids;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return List.of();
        }
    }

    @Override
    public <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens) {
        try {
            return structured(system, user, schema);
        } catch (RuntimeException e) {
            throw unavailableOr(e);
        }
    }

    @Override
    public ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns) {
        return runTools(system, user, tools, maxTurns, TurnListener.NONE);
    }

    @Override
    public ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns, TurnListener listener) {
        try {
            return loop(system, user, tools, maxTurns, listener);
        } catch (RuntimeException e) {
            throw unavailableOr(e);
        }
    }

    /** Provider-side problems (quota, bad token, server down, model not pulled) pause the run. */
    private RuntimeException unavailableOr(RuntimeException e) {
        return e instanceof AgentUnavailableException || !ProviderUnavailableException.isProviderSide(e)
                ? e : new ProviderUnavailableException(endpoint.label() + " at " + endpoint.baseUrl(), e);
    }

    private <T> Reply<T> structured(String system, String user, Class<T> schema) {
        var params = ChatCompletionCreateParams.builder()
                .model(modelId)
                .addSystemMessage(system)
                .addUserMessage(user)
                .responseFormat(schema, JsonSchemaLocalValidation.YES)
                .build();
        var completion = client().chat().completions().create(params);
        var choice = completion.choices().getFirst();
        long[] usage = completion.rawChatCompletion().usage()
                .map(u -> new long[] {u.promptTokens(), u.completionTokens()}).orElse(new long[] {0, 0});
        check(choice.finishReason(), choice.message().refusal(), completion.model(), 1, usage);
        T value = choice.message().content()
                .orElseThrow(() -> new IllegalStateException("model reply had no structured content"));
        return new Reply<>(value, served(completion.model()), usage[0], usage[1]);
    }

    private ToolLoop loop(String system, String user, List<Tool> tools, int maxTurns, TurnListener listener) {
        var params = ChatCompletionCreateParams.builder().model(modelId).addSystemMessage(system).addUserMessage(user);
        Map<String, Tool> byName = new LinkedHashMap<>();
        for (Tool t : tools) {
            byName.put(t.name(), t);
            params.addTool(definition(t));
        }
        long[] total = {0, 0};
        int turns = 0;
        String model = modelId;
        while (true) {
            ChatCompletion completion = client().chat().completions().create(params.build());
            turns++;
            model = completion.model();
            completion.usage().ifPresent(u -> {
                total[0] += u.promptTokens();
                total[1] += u.completionTokens();
            });
            ChatCompletion.Choice choice = completion.choices().getFirst();
            ChatCompletionMessage message = choice.message();
            check(choice.finishReason(), message.refusal(), model, turns, total);
            listener.onTurn(turns, message.content().orElse(""));
            List<ChatCompletionMessageFunctionToolCall> calls = message.toolCalls().orElse(List.of()).stream()
                    .filter(c -> c.isFunction()).map(c -> c.asFunction()).toList();
            if (calls.isEmpty()) {
                return new ToolLoop(message.content().orElse(""), served(model), total[0], total[1], turns);
            }
            if (turns >= maxTurns) {
                throw new IllegalStateException("agent loop stopped: turn budget of " + maxTurns + " exhausted (in="
                        + total[0] + " out=" + total[1] + ")");
            }
            params.addMessage(message);
            for (var call : calls) {
                params.addMessage(ChatCompletionToolMessageParam.builder().toolCallId(call.id())
                        .content(run(byName.get(call.function().name()), call.function().name(), call.function().arguments()))
                        .build());
            }
        }
    }

    private OpenAIClient client() {
        if (endpoint.token() == null || endpoint.token().isBlank()) {
            throw new AgentUnavailableException("no " + endpoint.label() + " token: " + endpoint.tokenHint());
        }
        if (client == null) {
            synchronized (this) {
                if (client == null) {
                    client = OpenAIOkHttpClient.builder().apiKey(endpoint.token()).baseUrl(endpoint.baseUrl())
                            .timeout(endpoint.timeout()).build();
                }
            }
        }
        return client;
    }

    /** Filtered or refused: a refusal, recorded and not retried. Cut off: the attempt fails. */
    private void check(ChatCompletion.Choice.FinishReason finish, java.util.Optional<String> refusal, String model,
                       int turn, long[] tokens) {
        boolean filtered = ChatCompletion.Choice.FinishReason.CONTENT_FILTER.equals(finish);
        if (filtered || refusal.filter(r -> !r.isBlank()).isPresent()) {
            Map<String, String> details = new LinkedHashMap<>();
            details.put("category", filtered ? "content_filter" : "model refusal");
            refusal.filter(r -> !r.isBlank()).ifPresent(r -> details.put("explanation", r));
            details.put("model", served(model));
            details.put("turn", String.valueOf(turn));
            details.put("inputTokens", String.valueOf(tokens[0]));
            details.put("outputTokens", String.valueOf(tokens[1]));
            throw new ModelRefusedException(details);
        }
        if (ChatCompletion.Choice.FinishReason.LENGTH.equals(finish)) {
            throw new IllegalStateException("model turn " + turn + " was cut off (length)");
        }
    }

    private String served(String model) {
        return endpoint.provider() + ":" + (model == null || model.isBlank() ? modelId : model);
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /** All parameters are strings. */
    static ChatCompletionFunctionTool definition(Tool t) {
        Map<String, Object> props = new LinkedHashMap<>();
        t.parameters().forEach((name, description) -> props.put(name, Map.of("type", "string", "description", description)));
        return ChatCompletionFunctionTool.builder().function(FunctionDefinition.builder()
                .name(t.name()).description(t.description())
                .parameters(FunctionParameters.builder()
                        .putAdditionalProperty("type", JsonValue.from("object"))
                        .putAdditionalProperty("properties", JsonValue.from(props))
                        .putAdditionalProperty("required", JsonValue.from(t.required()))
                        .build())
                .build()).build();
    }

    /** Runs one tool call through its handler; anything wrong is reported to the model, never thrown. */
    static String run(Tool tool, String name, String arguments) {
        if (tool == null) {
            return "ERROR: unknown tool " + name;
        }
        try {
            Map<String, String> args = new LinkedHashMap<>();
            Json.MAPPER.readTree(arguments == null || arguments.isBlank() ? "{}" : arguments).properties()
                    .forEach(e -> args.put(e.getKey(), e.getValue().isString() ? e.getValue().asString()
                            : e.getValue().toString()));
            return tool.handler().apply(args);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }
}
