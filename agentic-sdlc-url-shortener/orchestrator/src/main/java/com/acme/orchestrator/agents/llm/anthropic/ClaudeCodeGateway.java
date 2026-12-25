package com.acme.orchestrator.agents.llm.anthropic;

import com.acme.orchestrator.agents.llm.LlmGateway;

import com.acme.orchestrator.agents.AgentUnavailableException;
import com.acme.orchestrator.agents.ModelRefusedException;
import com.acme.orchestrator.agents.ProviderUnavailableException;
import com.acme.orchestrator.support.Json;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;

/**
 * Claude through the Claude Code program signed in to a Claude subscription (provider {@code claude-code}),
 * instead of the API: requests count against the plan's usage limits, not per-token billing.
 *
 * <p>For personal use on the machine where the person signed in: Anthropic does not allow products to offer
 * claude.ai sign-in to their users. A run that others reproduce uses the {@code anthropic} provider.
 *
 * <ul>
 *   <li>Each request runs {@code claude -p} once, in an empty temporary folder, with the role prompt as the
 *       whole system prompt, no settings files, hooks, plugins or saved session.</li>
 *   <li>Claude Code's built-in tools are turned off. An agent loop gets the orchestrator's own tools through
 *       {@link McpToolBridge}, so every write and test run passes the same guardrails as on the API.</li>
 *   <li>API credentials are removed from the program's environment: with {@code ANTHROPIC_API_KEY} set,
 *       Claude Code would bill the API instead of the subscription.</li>
 *   <li>A reached usage limit, an expired sign-in or a missing program pauses the run, like an API without
 *       credit: the person fixes the cause and resumes.</li>
 * </ul>
 */
public class ClaudeCodeGateway implements LlmGateway {

    public static final String PROVIDER = "claude-code";
    private static final String LABEL = "Claude Code (subscription)";
    /** Environment variables that would make Claude Code use an API account instead of the subscription. */
    static final List<String> API_CREDENTIALS = List.of("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN",
            "ANTHROPIC_BASE_URL", "ANTHROPIC_PROFILE", "CLAUDE_CODE_USE_BEDROCK", "CLAUDE_CODE_USE_VERTEX",
            "CLAUDE_CODE_USE_FOUNDRY", "CLAUDE_CODE_OAUTH_TOKEN");
    private static final List<String> LIMIT_WORDS = List.of("usage limit", "rate limit", "hit your limit",
            "limit reached", "/login", "not logged in", "log in", "credit balance", "overloaded", "authentication");
    private static final Set<Integer> UNAVAILABLE_STATUS = Set.of(401, 402, 403, 429, 500, 502, 503, 504, 529);

    /** Runs the program: one line of stream-json per event goes to {@code events}; returns the exit code. */
    @FunctionalInterface
    interface Cli {
        Exit run(List<String> args, Path dir, Path stdin, Duration timeout, Consumer<JsonNode> events);
    }

    record Exit(int code, String stderr) {
    }

    private final String model;
    private final String effort;
    private final Duration timeout;
    private final Cli cli;

    /** Created by {@link ModelRouter}; {@code command} is the program, e.g. {@code claude}, or blank to find it. */
    public ClaudeCodeGateway(String model, String effort, String command, Duration timeout) {
        this(model, effort, timeout, new SystemCli(command));
    }

    ClaudeCodeGateway(String model, String effort, Duration timeout, Cli cli) {
        this.model = model;
        this.effort = effort;
        this.timeout = timeout;
        this.cli = cli;
    }

    @Override
    public <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens) {
        try (Scratch dir = new Scratch()) {
            List<String> args = baseArgs(dir.write("system.md", system));
            args.addAll(List.of("--tools", "", "--json-schema", schemaFor(schema)));
            Outcome outcome = execute(args, dir, user, 0, TurnListener.NONE);
            JsonNode structured = outcome.result().get("structured_output");
            if (structured == null || structured.isNull()) {
                throw new IllegalStateException("model reply had no structured content: "
                        + clip(outcome.result().path("result").asString("")));
            }
            T value;
            try {
                value = com.anthropic.core.ObjectMappers.jsonMapper().readValue(Json.COMPACT.writeValueAsString(structured), schema);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("model reply did not match " + schema.getSimpleName() + ": " + e.getOriginalMessage(), e);
            }
            return new Reply<>(value, outcome.served(), outcome.input(), outcome.output(), outcome.thinking());
        }
    }

    @Override
    public ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns) {
        return runTools(system, user, tools, maxTurns, TurnListener.NONE);
    }

    @Override
    public ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns, TurnListener listener) {
        try (Scratch dir = new Scratch(); McpToolBridge bridge = new McpToolBridge(tools)) {
            List<String> args = baseArgs(dir.write("system.md", system));
            args.addAll(List.of("--tools", "", "--mcp-config", dir.write("mcp.json", bridge.mcpConfig()).toString(),
                    "--allowedTools", McpToolBridge.allowRule(), "--permission-mode", "dontAsk",
                    "--max-turns", String.valueOf(maxTurns)));
            Outcome outcome = execute(args, dir, user, maxTurns, listener);
            JsonNode usage = outcome.result().path("usage");
            return new ToolLoop(outcome.result().path("result").asString(outcome.lastText()), outcome.served(),
                    outcome.input(), outcome.output(), outcome.turns(),
                    usage.path("cache_read_input_tokens").asLong(0), usage.path("cache_creation_input_tokens").asLong(0));
        }
    }

    /** Arguments every request shares: print mode, events as JSON lines, nothing from the user's own setup. */
    private List<String> baseArgs(Path systemPrompt) {
        List<String> args = new ArrayList<>(List.of("-p", "--output-format", "stream-json", "--verbose",
                "--model", model, "--system-prompt-file", systemPrompt.toString(),
                "--setting-sources", "", "--strict-mcp-config", "--no-session-persistence",
                "--disable-slash-commands", "--permission-prompts", "none"));
        if (effort != null && !effort.isBlank()) {
            args.addAll(List.of("--effort", effort));
        }
        return args;
    }

    /** What one request produced: the final {@code result} event plus what the stream reported on the way. */
    record Outcome(JsonNode result, String served, long input, long output, int turns, String lastText, String thinking) {
    }

    private Outcome execute(List<String> args, Scratch dir, String user, int maxTurns, TurnListener listener) {
        Path stdin = dir.write("prompt.md", user);
        JsonNode[] result = {null};
        String[] served = {model};
        String[] lastText = {""};
        Set<String> turns = new LinkedHashSet<>();
        Map<String, StringBuilder> text = new LinkedHashMap<>();
        StringBuilder thinking = new StringBuilder();
        Exit exit;
        try {
            exit = cli.run(args, dir.path, stdin, timeout, event -> {
                switch (event.path("type").asString("")) {
                    case "system" -> {
                        if ("init".equals(event.path("subtype").asString(""))) {
                            served[0] = event.path("model").asString(model);
                            event.path("mcp_servers").forEach(s -> {
                                String status = s.path("status").asString("");
                                if (McpToolBridge.SERVER.equals(s.path("name").asString("")) && !"connected".equals(status)) {
                                    throw new IllegalStateException("Claude Code could not reach the orchestrator's tools ("
                                            + status + ")");
                                }
                            });
                        }
                    }
                    case "assistant" -> {
                        JsonNode message = event.path("message");
                        String id = message.path("id").asString(String.valueOf(turns.size()));
                        if (turns.add(id) && turns.size() > 1) {
                            String previous = turns.stream().skip(turns.size() - 2).findFirst().orElse("");
                            listener.onTurn(turns.size() - 1, text.getOrDefault(previous, new StringBuilder()).toString());
                        }
                        message.path("content").forEach(block -> {
                            String thought = "thinking".equals(block.path("type").asString("")) ? block.path("thinking").asString("") : "";
                            if (!thought.isBlank()) {
                                thinking.append(thought.strip()).append('\n');
                                listener.onThinking(turns.size(), thought.strip());
                            }
                            if ("text".equals(block.path("type").asString(""))) {
                                text.computeIfAbsent(id, k -> new StringBuilder()).append(block.path("text").asString(""));
                                lastText[0] = text.get(id).toString();
                            }
                        });
                        if (maxTurns > 0 && turns.size() > maxTurns) {
                            throw new IllegalStateException("agent loop stopped: turn budget of " + maxTurns + " exhausted");
                        }
                    }
                    case "result" -> result[0] = event;
                    default -> { }
                }
            });
        } catch (RuntimeException e) {
            throw e instanceof AgentUnavailableException || e instanceof IllegalStateException ? e
                    : new ProviderUnavailableException(LABEL, e);
        }
        if (!turns.isEmpty()) {
            String last = turns.stream().reduce((a, b) -> b).orElse("");
            listener.onTurn(turns.size(), text.getOrDefault(last, new StringBuilder()).toString());
        }
        if (result[0] == null) {
            String reason = "Claude Code ended (exit " + exit.code() + ") without a result: " + clip(exit.stderr());
            throw unavailable(reason) ? new ProviderUnavailableException(LABEL, new IllegalStateException(reason))
                    : new IllegalStateException(reason);
        }
        check(result[0], served[0], maxTurns);
        JsonNode usage = result[0].path("usage");
        return new Outcome(result[0], PROVIDER + ":" + served[0], usage.path("input_tokens").asLong(0),
                usage.path("output_tokens").asLong(0), Math.max(turns.size(), result[0].path("num_turns").asInt(0)),
                lastText[0], thinking.toString().strip());
    }

    /** A declined, truncated or failed request fails the attempt; a usage limit or sign-in problem pauses the run. */
    private static void check(JsonNode result, String served, int maxTurns) {
        String stop = result.path("stop_reason").asString("");
        if ("refusal".equals(stop)) {
            Map<String, String> details = new LinkedHashMap<>();
            details.put("category", result.path("stop_details").path("category").asString("not reported"));
            details.put("model", PROVIDER + ":" + served);
            details.put("inputTokens", String.valueOf(result.path("usage").path("input_tokens").asLong(0)));
            details.put("outputTokens", String.valueOf(result.path("usage").path("output_tokens").asLong(0)));
            throw new ModelRefusedException(details);
        }
        if (!result.path("is_error").asBoolean(false)) {
            if ("max_tokens".equals(stop)) {
                throw new IllegalStateException("model reply truncated");
            }
            return;
        }
        String subtype = result.path("subtype").asString("");
        if ("error_max_turns".equals(subtype)) {
            throw new IllegalStateException("agent loop stopped: turn budget of " + maxTurns + " exhausted");
        }
        String reason = subtype + ": " + clip(result.path("result").asString(String.valueOf(result.path("errors"))));
        int status = result.path("api_error_status").asInt(0);
        if (UNAVAILABLE_STATUS.contains(status) || unavailable(reason)) {
            throw new ProviderUnavailableException(LABEL, new IllegalStateException(reason));
        }
        throw new IllegalStateException("Claude Code request failed: " + reason);
    }

    private static boolean unavailable(String reason) {
        String lower = reason.toLowerCase(Locale.ROOT);
        return LIMIT_WORDS.stream().anyMatch(lower::contains);
    }

    /** The JSON schema the API would get for {@code schema}, so replies have the same shape on both providers. */
    static String schemaFor(Class<?> schema) {
        var format = ClaudeGateway.structuredParams("schema", "s", "u", schema, 1).rawParams().outputConfig()
                .flatMap(c -> c.format())
                .orElseThrow(() -> new IllegalStateException("no JSON schema for " + schema.getSimpleName()));
        // The SDK keeps the derived schema as raw JSON (its typed view rejects "$schema"), so write that.
        com.fasterxml.jackson.databind.JsonNode node = com.anthropic.core.ObjectMappers.jsonMapper()
                .valueToTree(format).get("schema");
        if (node == null || !node.isObject()) {
            throw new IllegalStateException("no JSON schema for " + schema.getSimpleName());
        }
        // Claude Code's validator knows no draft by URI; the API ignores the marker too.
        ((com.fasterxml.jackson.databind.node.ObjectNode) node).remove("$schema");
        return node.toString();
    }

    private static String clip(String s) {
        String one = s == null ? "" : s.strip();
        return one.length() > 500 ? one.substring(0, 500) + "..." : one;
    }

    /** A temporary folder for one request: the prompts and tool config, deleted afterwards. */
    private static final class Scratch implements AutoCloseable {
        final Path path;

        Scratch() {
            try {
                path = Files.createTempDirectory("claude-code-");
            } catch (IOException e) {
                throw new IllegalStateException("cannot create a temporary folder: " + e.getMessage(), e);
            }
        }

        Path write(String name, String content) {
            try {
                return Files.writeString(path.resolve(name), content == null ? "" : content, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("cannot write " + name + ": " + e.getMessage(), e);
            }
        }

        @Override
        public void close() {
            try (Stream<Path> files = Files.walk(path)) {
                files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (IOException ignored) {
                // A leftover temporary folder holds only this request's prompts.
            }
        }
    }

    /** The real program. */
    static final class SystemCli implements Cli {
        private final String command;

        SystemCli(String command) {
            this.command = command == null ? "" : command.strip();
        }

        @Override
        public Exit run(List<String> args, Path dir, Path stdin, Duration timeout, Consumer<JsonNode> events) {
            List<String> line = new ArrayList<>();
            line.add(program());
            boolean windows = isWindows();
            args.forEach(a -> line.add(windows ? windowsArg(a) : a));
            ProcessBuilder pb = new ProcessBuilder(line).directory(dir.toFile()).redirectInput(stdin.toFile());
            API_CREDENTIALS.forEach(pb.environment()::remove);
            // A tool call may be a whole Maven test run, and a file read a large file: Claude Code's own limits
            // on tool time and tool output must not cut them short where the API gateway would not.
            pb.environment().put("MCP_TOOL_TIMEOUT", String.valueOf(timeout.toMillis()));
            pb.environment().put("MAX_MCP_OUTPUT_TOKENS", "100000");
            Process process;
            try {
                process = pb.start();
            } catch (IOException e) {
                throw new ProviderUnavailableException(LABEL, new IllegalStateException("cannot start Claude Code ('"
                        + line.getFirst() + "'): install it and sign in, or set orchestrator.providers.claude-code.command", e));
            }
            StringBuilder stderr = new StringBuilder();
            Thread errors = Thread.ofVirtual().start(() -> {
                try (BufferedReader r = process.errorReader(StandardCharsets.UTF_8)) {
                    r.lines().forEach(l -> {
                        synchronized (stderr) {
                            if (stderr.length() < 4000) {
                                stderr.append(l).append('\n');
                            }
                        }
                    });
                } catch (IOException ignored) {
                    // The process ended.
                }
            });
            Thread watchdog = Thread.ofVirtual().start(() -> {
                try {
                    if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    process.destroyForcibly();
                }
            });
            try (BufferedReader out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = out.readLine()) != null) {
                    if (l.isBlank() || !l.startsWith("{")) {
                        continue;
                    }
                    events.accept(Json.MAPPER.readTree(l));
                }
                int code = process.waitFor();
                errors.join(Duration.ofSeconds(5));
                if (watchdog.isAlive()) {
                    watchdog.interrupt();
                }
                synchronized (stderr) {
                    return new Exit(code, stderr.toString());
                }
            } catch (IOException e) {
                throw new IllegalStateException("reading Claude Code's output failed: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while Claude Code was running", e);
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            }
        }

        /** The configured program, else {@code claude} on the PATH, else the copy inside the VS Code extension. */
        String program() {
            if (!command.isBlank()) {
                return command;
            }
            String exe = isWindows() ? "claude.exe" : "claude";
            Optional<Path> onPath = Stream.of(System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator))
                    .filter(p -> !p.isBlank()).map(p -> Path.of(p, exe)).filter(Files::isRegularFile).findFirst();
            if (onPath.isPresent()) {
                return onPath.get().toString();
            }
            return vscodeCopy(Path.of(System.getProperty("user.home"), ".vscode", "extensions"), exe).map(Path::toString).orElse(exe);
        }

        /** The newest {@code anthropic.claude-code-<version>} extension's bundled program. */
        static Optional<Path> vscodeCopy(Path extensions, String exe) {
            if (!Files.isDirectory(extensions)) {
                return Optional.empty();
            }
            try (Stream<Path> dirs = Files.list(extensions)) {
                return dirs.filter(d -> d.getFileName().toString().startsWith("anthropic.claude-code-"))
                        .map(d -> d.resolve("resources").resolve("native-binary").resolve(exe))
                        .filter(Files::isRegularFile)
                        .max(Comparator.comparing(p -> version(p.getParent().getParent().getParent().getFileName().toString())));
            } catch (IOException e) {
                return Optional.empty();
            }
        }

        /** {@code anthropic.claude-code-2.1.357-win32-x64} sorts by its numeric version. */
        static String version(String folder) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)").matcher(folder);
            return m.find() ? String.format("%06d.%06d.%06d", Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3))) : folder;
        }

        private static boolean isWindows() {
            return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        }
    }

    /**
     * One argument as a Windows program reads it back. Java wraps an argument with spaces in quotes but does not
     * escape quotes inside it, so JSON would reach the program mangled; this escapes them the way the C runtime
     * parses them, and passes an empty argument as {@code ""}.
     */
    static String windowsArg(String arg) {
        if (arg.isEmpty()) {
            return "\"\"";
        }
        if (arg.indexOf('"') < 0) {
            return arg;
        }
        boolean wrap = arg.chars().anyMatch(c -> c == ' ' || c == '\t');
        StringBuilder out = new StringBuilder(wrap ? "\"" : "");
        int backslashes = 0;
        for (char c : arg.toCharArray()) {
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                out.append("\\".repeat(backslashes * 2 + 1)).append('"');
            } else {
                out.append("\\".repeat(backslashes)).append(c);
            }
            backslashes = 0;
        }
        out.append("\\".repeat(wrap ? backslashes * 2 : backslashes));
        if (wrap) {
            out.append('"');
        }
        return out.toString();
    }
}
