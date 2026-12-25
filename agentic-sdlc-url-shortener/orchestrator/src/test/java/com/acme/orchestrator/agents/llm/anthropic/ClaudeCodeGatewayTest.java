package com.acme.orchestrator.agents.llm.anthropic;

import com.acme.orchestrator.agents.llm.LlmGateway;
import com.acme.orchestrator.agents.llm.Schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.acme.orchestrator.agents.ModelRefusedException;
import com.acme.orchestrator.agents.ProviderUnavailableException;
import com.acme.orchestrator.support.Json;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** The Claude Code provider against scripted program output: flags, event parsing, errors, the tool bridge. */
class ClaudeCodeGatewayTest {

    record Sum(int total) {
    }

    /** A scripted program: records what it was given and replays stream-json lines. */
    static final class Script implements ClaudeCodeGateway.Cli {
        final List<String> lines;
        List<String> args;
        String stdin;
        String system;
        String mcp;

        Script(String... lines) {
            this.lines = List.of(lines);
        }

        @Override
        public ClaudeCodeGateway.Exit run(List<String> args, Path dir, Path stdinFile, Duration timeout,
                                          java.util.function.Consumer<JsonNode> events) {
            this.args = args;
            try {
                stdin = Files.readString(stdinFile);
                system = Files.readString(Path.of(args.get(args.indexOf("--system-prompt-file") + 1)));
                int i = args.indexOf("--mcp-config");
                mcp = i < 0 ? null : Files.readString(Path.of(args.get(i + 1)));
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            lines.forEach(l -> events.accept(Json.MAPPER.readTree(l)));
            return new ClaudeCodeGateway.Exit(0, "");
        }
    }

    private static ClaudeCodeGateway gateway(Script script) {
        return new ClaudeCodeGateway("claude-sonnet-5-5", "medium", Duration.ofMinutes(1), script);
    }

    private static final String INIT = "{\"type\":\"system\",\"subtype\":\"init\",\"model\":\"claude-sonnet-5-5\","
            + "\"mcp_servers\":[{\"name\":\"orchestrator\",\"status\":\"connected\"}]}";

    private static String result(String extra) {
        return "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"stop_reason\":\"end_turn\",\"num_turns\":1,"
                + "\"usage\":{\"input_tokens\":12,\"output_tokens\":7,\"cache_read_input_tokens\":100,"
                + "\"cache_creation_input_tokens\":50}" + extra + "}";
    }

    @Test
    void askSendsTheRolePromptAndSchemaAndReadsTheStructuredReply() {
        Script script = new Script(INIT, result(",\"result\":\"{}\",\"structured_output\":{\"total\":42}"));
        var reply = gateway(script).ask("SYSTEM PROMPT", "USER BRIEF", Sum.class, 1000);

        assertThat(reply.value().total()).isEqualTo(42);
        assertThat(reply.model()).isEqualTo("claude-code:claude-sonnet-5-5");
        assertThat(reply.inputTokens()).isEqualTo(12);
        assertThat(script.system).isEqualTo("SYSTEM PROMPT");
        assertThat(script.stdin).isEqualTo("USER BRIEF");
        String schema = script.args.get(script.args.indexOf("--json-schema") + 1);
        assertThat(Json.MAPPER.readTree(schema).path("properties").has("total")).isTrue();
        assertThat(schema).doesNotContain("$schema");
        // Nothing of the user's own setup, no built-in tools, no saved session.
        assertThat(script.args).contains("-p", "--no-session-persistence", "--strict-mcp-config", "--disable-slash-commands")
                .containsSequence("--tools", "").containsSequence("--setting-sources", "")
                .containsSequence("--model", "claude-sonnet-5-5").containsSequence("--effort", "medium");
    }

    @Test
    void theAgentsSchemasStayWellUnderTheCommandLineLimit() {
        for (Class<?> c : List.of(Schemas.Spec.class, Schemas.Design.class, Schemas.Plan.class)) {
            assertThat(ClaudeCodeGateway.schemaFor(c).length()).as(c.getSimpleName()).isLessThan(16_000);
        }
    }

    @Test
    void toolLoopOffersOnlyTheBridgeAndReportsEachTurn() {
        Script script = new Script(INIT,
                "{\"type\":\"assistant\",\"message\":{\"id\":\"m1\",\"content\":[{\"type\":\"text\",\"text\":\"Reading files.\"},"
                        + "{\"type\":\"tool_use\",\"name\":\"mcp__orchestrator__read_file\"}]}}",
                "{\"type\":\"user\",\"message\":{}}",
                "{\"type\":\"assistant\",\"message\":{\"id\":\"m2\",\"content\":[{\"type\":\"text\",\"text\":\"All done.\"}]}}",
                result(",\"num_turns\":2,\"result\":\"All done.\""));
        List<String> turns = new ArrayList<>();
        var loop = gateway(script).runTools("SYS", "BRIEF", List.of(), 30, (n, text) -> turns.add(n + ":" + text));

        assertThat(loop.finalText()).isEqualTo("All done.");
        assertThat(loop.turns()).isEqualTo(2);
        assertThat(loop.cacheReadTokens()).isEqualTo(100);
        assertThat(loop.cacheWriteTokens()).isEqualTo(50);
        assertThat(turns).containsExactly("1:Reading files.", "2:All done.");
        assertThat(script.args).containsSequence("--tools", "").containsSequence("--allowedTools", "mcp__orchestrator")
                .containsSequence("--permission-mode", "dontAsk").containsSequence("--max-turns", "30");
        assertThat(Json.MAPPER.readTree(script.mcp).path("mcpServers").path("orchestrator").path("url").asString())
                .startsWith("http://127.0.0.1:");
    }

    @Test
    void reasoningThatClaudeCodeStreamsReachesTheListenerAndTheReply() {
        String thinkingTurn = "{\"type\":\"assistant\",\"message\":{\"id\":\"m1\",\"content\":["
                + "{\"type\":\"thinking\",\"thinking\":\"The redirect points at swagger.\"},"
                + "{\"type\":\"thinking\",\"thinking\":\"\"},"   // an empty block (summaries off) is not reported
                + "{\"type\":\"text\",\"text\":\"Changing it.\"}]}}";
        List<String> thoughts = new ArrayList<>();
        gateway(new Script(INIT, thinkingTurn, result(",\"result\":\"Changing it.\""))).runTools("s", "u", List.of(), 5,
                new LlmGateway.TurnListener() {
                    @Override
                    public void onTurn(int turn, String text) {
                    }

                    @Override
                    public void onThinking(int turn, String summary) {
                        thoughts.add(turn + ":" + summary);
                    }
                });
        assertThat(thoughts).containsExactly("1:The redirect points at swagger.");

        var reply = gateway(new Script(INIT, thinkingTurn, result(",\"structured_output\":{\"total\":3}"))).ask("s", "u", Sum.class, 10);
        assertThat(reply.thinking()).isEqualTo("The redirect points at swagger.");
    }

    @Test
    void aUsageLimitOrExpiredSignInPausesTheRun() {
        String limit = "{\"type\":\"result\",\"subtype\":\"error_during_execution\",\"is_error\":true,"
                + "\"result\":\"Claude AI usage limit reached|1767000000\"}";
        assertThatThrownBy(() -> gateway(new Script(INIT, limit)).ask("s", "u", Sum.class, 10))
                .isInstanceOf(ProviderUnavailableException.class).hasMessageContaining("usage limit");

        String login = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"api_error_status\":401,"
                + "\"result\":\"Invalid API key · Please run /login\"}";
        assertThatThrownBy(() -> gateway(new Script(INIT, login)).ask("s", "u", Sum.class, 10))
                .isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void otherFailuresFailTheAttempt() {
        String turns = "{\"type\":\"result\",\"subtype\":\"error_max_turns\",\"is_error\":true}";
        assertThatThrownBy(() -> gateway(new Script(INIT, turns)).runTools("s", "u", List.of(), 3))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("turn budget of 3");

        String refusal = result(",\"stop_reason\":\"refusal\",\"stop_details\":{\"category\":\"cyber\"}")
                .replace("\"stop_reason\":\"end_turn\",", "");
        assertThatThrownBy(() -> gateway(new Script(INIT, refusal)).ask("s", "u", Sum.class, 10))
                .isInstanceOf(ModelRefusedException.class).hasMessageContaining("cyber");

        assertThatThrownBy(() -> gateway(new Script(INIT)).ask("s", "u", Sum.class, 10))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("without a result");

        String broken = INIT.replace("connected", "failed");
        assertThatThrownBy(() -> gateway(new Script(broken)).runTools("s", "u", List.of(), 3))
                .hasMessageContaining("could not reach the orchestrator's tools");
    }

    @Test
    void theProgramNeverSeesApiCredentials() {
        assertThat(ClaudeCodeGateway.API_CREDENTIALS).contains("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL");
    }

    @Test
    void windowsArgumentsKeepQuotesBackslashesAndEmptyValues() {
        assertThat(ClaudeCodeGateway.windowsArg("")).isEqualTo("\"\"");
        assertThat(ClaudeCodeGateway.windowsArg("plain")).isEqualTo("plain");
        assertThat(ClaudeCodeGateway.windowsArg("{\"a\":1}")).isEqualTo("{\\\"a\\\":1}");
        assertThat(ClaudeCodeGateway.windowsArg("{\"a\": \"x\\\"y\"}")).isEqualTo("\"{\\\"a\\\": \\\"x\\\\\\\"y\\\"}\"");
        assertThat(ClaudeCodeGateway.windowsArg("say \"hi\" C:\\dir\\")).isEqualTo("\"say \\\"hi\\\" C:\\dir\\\\\"");
    }

    @Test
    void findsTheNewestCopyInsideTheVsCodeExtension(@TempDir Path extensions) throws Exception {
        for (String v : List.of("2.1.9", "2.1.357", "2.1.36")) {
            Path bin = extensions.resolve("anthropic.claude-code-" + v + "-win32-x64").resolve("resources").resolve("native-binary");
            Files.createDirectories(bin);
            Files.writeString(bin.resolve("claude.exe"), "");
        }
        Files.createDirectories(extensions.resolve("someone.else-9.9.9"));
        assertThat(ClaudeCodeGateway.SystemCli.vscodeCopy(extensions, "claude.exe")).get().asString()
                .contains("anthropic.claude-code-2.1.357-win32-x64");
        assertThat(ClaudeCodeGateway.SystemCli.vscodeCopy(extensions.resolve("missing"), "claude.exe")).isEmpty();
    }

    @Test
    void theBridgeServesTheToolsOverMcp() throws Exception {
        List<Map<String, String>> calls = new ArrayList<>();
        var tool = new LlmGateway.Tool("write_file", "Writes a file.", Map.of("path", "where", "content", "what"),
                List.of("path", "content"), args -> {
                    calls.add(args);
                    if (args.get("path").startsWith("/")) {
                        throw new IllegalArgumentException("absolute paths are not allowed");
                    }
                    return "wrote " + args.get("path");
                });
        HttpClient http = HttpClient.newHttpClient();
        try (McpToolBridge bridge = new McpToolBridge(List.of(tool))) {
            JsonNode init = post(http, bridge.url(), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"2025-06-18\"}}");
            assertThat(init.path("result").path("protocolVersion").asString()).isEqualTo("2025-06-18");
            assertThat(init.path("result").path("capabilities").has("tools")).isTrue();

            var note = http.send(HttpRequest.newBuilder(URI.create(bridge.url()))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(note.statusCode()).isEqualTo(202);

            JsonNode list = post(http, bridge.url(), "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            JsonNode described = list.path("result").path("tools").get(0);
            assertThat(described.path("name").asString()).isEqualTo("write_file");
            assertThat(described.path("inputSchema").path("properties").path("path").path("type").asString()).isEqualTo("string");

            JsonNode ok = post(http, bridge.url(), "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"src/A.java\",\"content\":\"class A {}\"}}}");
            assertThat(ok.path("result").path("content").get(0).path("text").asString()).isEqualTo("wrote src/A.java");
            assertThat(ok.path("result").path("isError").asBoolean()).isFalse();

            JsonNode refused = post(http, bridge.url(), "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"/etc/x\",\"content\":\"\"}}}");
            assertThat(refused.path("result").path("isError").asBoolean()).isTrue();
            assertThat(refused.path("result").path("content").get(0).path("text").asString()).contains("absolute paths");

            JsonNode unknown = post(http, bridge.url(), "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"resources/list\"}");
            assertThat(unknown.path("error").path("code").asInt()).isEqualTo(-32601);

            // Only the address with the random token answers.
            var guess = http.send(HttpRequest.newBuilder(URI.create(bridge.url().replaceAll("/mcp/.*", "/mcp/guess")))
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(guess.statusCode()).isEqualTo(404);
        }
        assertThat(calls).hasSize(2).first().satisfies(a -> assertThat(a).containsEntry("content", "class A {}"));
    }

    private static JsonNode post(HttpClient http, String url, String body) throws Exception {
        var response = http.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return Json.MAPPER.readTree(response.body());
    }
}
