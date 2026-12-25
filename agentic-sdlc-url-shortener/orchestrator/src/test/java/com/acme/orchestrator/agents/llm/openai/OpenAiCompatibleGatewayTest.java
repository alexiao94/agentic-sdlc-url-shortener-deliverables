package com.acme.orchestrator.agents.llm.openai;

import com.acme.orchestrator.agents.llm.LlmGateway;
import com.acme.orchestrator.agents.llm.Schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.agents.AgentUnavailableException;
import com.acme.orchestrator.agents.ModelRefusedException;
import com.acme.orchestrator.agents.ProviderUnavailableException;
import com.acme.orchestrator.support.Json;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * GitHub Models and Ollama through the OpenAI SDK, against an in-process server that speaks the
 * OpenAI-compatible chat completions API: what the orchestrator sends, and how it handles tool calls,
 * filtered and structured replies, and a provider that cannot serve.
 */
class OpenAiCompatibleGatewayTest {

    HttpServer server;
    final Deque<String> replies = new ArrayDeque<>();
    final List<JsonNode> requests = new ArrayList<>();
    final List<String> authorizations = new ArrayList<>();
    /** Status and body for any request that is not a chat completion (e.g. GET /models). */
    volatile int otherStatus = 404;
    volatile String otherBody = "{\"error\":{\"message\":\"not here\"}}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            boolean chat = path.endsWith("/chat/completions");
            if (chat) {
                requests.add(Json.MAPPER.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            }
            byte[] body = (chat && !replies.isEmpty() ? replies.poll() : otherBody).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(chat ? 200 : otherStatus, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    OpenAiCompatibleGateway gateway(String token) {
        return new OpenAiCompatibleGateway(new OpenAiCompatibleGateway.Endpoint("github", "GitHub Models",
                url("/inference"), token, "set GITHUB_MODELS_TOKEN", Duration.ofSeconds(10)), "openai/gpt-4.1");
    }

    OpenAiCompatibleGateway ollama(String model) {
        return OpenAiCompatibleGateway.ollama(model, url("/v1"), Duration.ofSeconds(10));
    }

    static String completion(String message, String finishReason, int in, int out) {
        return """
                {"id":"chatcmpl-1","object":"chat.completion","created":1767225600,"model":"openai/gpt-4.1",
                 "choices":[{"index":0,"message":%s,"finish_reason":"%s","logprobs":null}],
                 "usage":{"prompt_tokens":%d,"completion_tokens":%d,"total_tokens":%d}}
                """.formatted(message, finishReason, in, out, in + out);
    }

    static String toolCall(String name, String args) {
        return completion("""
                {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
                 "function":{"name":"%s","arguments":%s}}]}
                """.formatted(name, Json.MAPPER.writeValueAsString(args)), "tool_calls", 100, 20);
    }

    static String text(String content, String finishReason) {
        return completion("{\"role\":\"assistant\",\"content\":" + Json.MAPPER.writeValueAsString(content) + "}",
                finishReason, 150, 30);
    }

    @Test
    void theAgentLoopRunsOurToolHandlersAndSendsTheirResultsBack() {
        replies.add(toolCall("read_file", "{\"path\":\"src/A.java\"}"));
        replies.add(text("All done.", "stop"));
        List<String> calls = new ArrayList<>();
        var tool = new LlmGateway.Tool("read_file", "Read one file", Map.of("path", "Path"), List.of("path"),
                args -> {
                    calls.add(args.get("path"));
                    return "CONTENT-OF-A";
                });
        var loop = gateway("tok-123").runTools("SYSTEM-PROMPT", "USER-BRIEF", List.of(tool), 10);

        assertThat(calls).containsExactly("src/A.java");
        assertThat(loop.finalText()).isEqualTo("All done.");
        assertThat(loop.turns()).isEqualTo(2);
        assertThat(loop.inputTokens()).isEqualTo(250);
        assertThat(loop.outputTokens()).isEqualTo(50);
        assertThat(loop.model()).isEqualTo("github:openai/gpt-4.1");
        // What went over the wire: the model id, the system prompt, our tool, the token, and the tool result.
        JsonNode first = requests.get(0);
        assertThat(first.path("model").asString()).isEqualTo("openai/gpt-4.1");
        assertThat(first.toString()).contains("SYSTEM-PROMPT", "USER-BRIEF");
        assertThat(first.path("tools").get(0).path("function").path("name").asString()).isEqualTo("read_file");
        assertThat(authorizations.get(0)).isEqualTo("Bearer tok-123");
        assertThat(requests.get(1).toString()).contains("CONTENT-OF-A", "call_1");
    }

    @Test
    void theTurnBudgetEndsALoopThatNeverFinishes() {
        for (int i = 0; i < 3; i++) {
            replies.add(toolCall("read_file", "{\"path\":\"x\"}"));
        }
        var tool = new LlmGateway.Tool("read_file", "Read", Map.of("path", "Path"), List.of("path"), args -> "x");
        assertThatThrownBy(() -> gateway("t").runTools("s", "u", List.of(tool), 2)).hasMessageContaining("turn budget of 2");
    }

    @Test
    void aReplyTheProviderFilteredIsARecordedRefusalNotARetry() {
        replies.add(text("", "content_filter"));
        assertThatThrownBy(() -> gateway("t").runTools("s", "u", List.of(), 5))
                .isInstanceOf(ModelRefusedException.class)
                .satisfies(e -> assertThat(((ModelRefusedException) e).details())
                        .containsEntry("model", "github:openai/gpt-4.1").containsKey("category"));
        replies.add(text("{\"summary\":\"cut", "length"));
        assertThatThrownBy(() -> gateway("t").ask("s", "u", Schemas.Plan.class, 100)).hasMessageContaining("cut off");
    }

    @Test
    void structuredRepliesAreParsedIntoTheSchemaRecord() {
        replies.add(text("""
                {"summary":"foundation first","tasks":[{"id":"T1","title":"Skeleton","description":"pom and schema",
                 "dependsOn":[],"requirements":["REQ-1"],"files":["pom.xml"]}]}""", "stop"));
        var reply = gateway("t").ask("SYSTEM", "Plan this", Schemas.Plan.class, 4000);
        assertThat(reply.value().tasks()).extracting(Schemas.PlanTask::id).containsExactly("T1");
        assertThat(reply.model()).isEqualTo("github:openai/gpt-4.1");
        assertThat(requests.get(0).toString()).contains("Plan this");
        // The schema record becomes a strict JSON-schema response format.
        JsonNode format = requests.get(0).path("response_format");
        assertThat(format.path("type").asString()).isEqualTo("json_schema");
        assertThat(format.path("json_schema").path("schema").path("properties").has("tasks")).isTrue();
    }

    @Test
    void withoutATokenTheAgentIsUnavailableAndNothingIsSent() {
        assertThatThrownBy(() -> gateway("").ask("s", "u", Schemas.Plan.class, 10))
                .isInstanceOf(AgentUnavailableException.class).hasMessageContaining("GITHUB_MODELS_TOKEN");
        assertThat(requests).isEmpty();
    }

    @Test
    void ollamaNeedsNoTokenAndRecordsTheLocalModel() {
        replies.add(text("Done locally.", "stop"));
        var loop = ollama("qwen2.5-coder:32b").runTools("s", "u", List.of(), 5);
        assertThat(loop.finalText()).isEqualTo("Done locally.");
        // The fake server echoes GitHub's model id in its reply; the provider prefix is Ollama's.
        assertThat(loop.model()).startsWith("ollama:");
        assertThat(requests.get(0).path("model").asString()).isEqualTo("qwen2.5-coder:32b");
        assertThat(authorizations.get(0)).isEqualTo("Bearer ollama");
    }

    @Test
    void anOllamaThatIsNotRunningPausesTheRunInsteadOfFailingTheStage() throws IOException {
        int port;
        try (var socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();   // free, and nothing listens on it once closed
        }
        var down = OpenAiCompatibleGateway.ollama("llama3.1", "http://127.0.0.1:" + port + "/v1", Duration.ofSeconds(5));
        assertThatThrownBy(() -> down.runTools("s", "u", List.of(), 5))
                .isInstanceOf(ProviderUnavailableException.class).hasMessageContaining("Ollama");
    }

    @Test
    void aModelThatWasNeverPulledPausesTheRun() {
        // No reply queued: the chat endpoint answers 200 with this body, so ask for a 404 everywhere.
        server.removeContext("/");
        server.createContext("/", exchange -> {
            byte[] body = "{\"error\":{\"message\":\"model \\\"nope\\\" not found, try pulling it first\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(404, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        assertThatThrownBy(() -> ollama("nope").ask("s", "u", Schemas.Plan.class, 10))
                .isInstanceOf(ProviderUnavailableException.class).hasMessageContaining("not found");
    }

    @Test
    void theModelsPulledLocallyAreListedAndAServerThatIsDownListsNone() {
        otherStatus = 200;
        otherBody = "{\"object\":\"list\",\"data\":[{\"id\":\"qwen2.5-coder:32b\",\"object\":\"model\"},"
                + "{\"id\":\"llama3.1:8b\",\"object\":\"model\"}]}";
        assertThat(OpenAiCompatibleGateway.listModels(url("/v1"), Duration.ofSeconds(2)))
                .containsExactly("qwen2.5-coder:32b", "llama3.1:8b");
        server.stop(0);
        assertThat(OpenAiCompatibleGateway.listModels(url("/v1"), Duration.ofSeconds(1))).isEmpty();
    }
}
