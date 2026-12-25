package com.acme.orchestrator.agents.llm.anthropic;

import com.acme.orchestrator.agents.llm.LlmGateway;

import com.acme.orchestrator.support.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;

/**
 * The orchestrator's in-process tools, offered to a Claude Code process as an MCP server (streamable HTTP,
 * plain JSON replies). Claude Code runs with its own built-in tools turned off, so every file write and test
 * run still goes through the tool handlers, which apply the orchestrator's guardrails.
 *
 * <p>It listens on the loopback interface only, at a path with a random token, for the length of one agent
 * loop: other local programs cannot guess the address, and nothing is reachable after {@link #close()}.
 */
final class McpToolBridge implements AutoCloseable {

    /** The MCP server name Claude Code sees; its tools are named {@code mcp__orchestrator__<tool>}. */
    static final String SERVER = "orchestrator";
    private static final String LATEST_PROTOCOL = "2025-06-18";

    private final Map<String, LlmGateway.Tool> tools = new LinkedHashMap<>();
    private final HttpServer server;
    private final String path;

    McpToolBridge(List<LlmGateway.Tool> tools) {
        tools.forEach(t -> this.tools.put(t.name(), t));
        byte[] token = new byte[16];
        new SecureRandom().nextBytes(token);
        this.path = "/mcp/" + HexFormat.of().formatHex(token);
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException("cannot start the tool bridge for Claude Code: " + e.getMessage(), e);
        }
        server.createContext(path, this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    /** Where Claude Code reaches the tools. */
    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    /** The {@code --mcp-config} document naming this server. */
    String mcpConfig() {
        return Json.COMPACT.writeValueAsString(Map.of("mcpServers", Map.of(SERVER, Map.of("type", "http", "url", url()))));
    }

    /** The {@code --allowedTools} entry that lets Claude Code call every tool of this server without asking. */
    static String allowRule() {
        return "mcp__" + SERVER;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())) {
                // No server-initiated messages: the client must not open an event stream.
                exchange.getResponseHeaders().add("Allow", "POST");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode request;
            try {
                request = Json.MAPPER.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                send(exchange, 400, error(null, -32700, "parse error"));
                return;
            }
            Object reply = request.isArray() ? batch(request) : answer(request);
            if (reply == null) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            send(exchange, 200, reply);
        }
    }

    private Object batch(JsonNode requests) {
        List<Object> replies = new ArrayList<>();
        requests.forEach(r -> {
            Object reply = answer(r);
            if (reply != null) {
                replies.add(reply);
            }
        });
        return replies.isEmpty() ? null : replies;
    }

    /** One JSON-RPC message; null for a notification, which gets no reply. */
    Object answer(JsonNode request) {
        JsonNode id = request.get("id");
        String method = request.path("method").asString("");
        if (id == null || id.isNull()) {
            return null;
        }
        return switch (method) {
            case "initialize" -> result(id, Map.of(
                    "protocolVersion", request.path("params").path("protocolVersion").asString(LATEST_PROTOCOL),
                    "capabilities", Map.of("tools", Map.of("listChanged", false)),
                    "serverInfo", Map.of("name", SERVER, "version", "1.0.0")));
            case "ping" -> result(id, Map.of());
            case "tools/list" -> result(id, Map.of("tools", tools.values().stream().map(McpToolBridge::describe).toList()));
            case "tools/call" -> result(id, call(request.path("params")));
            default -> error(id, -32601, "method not found: " + method);
        };
    }

    private static Map<String, Object> describe(LlmGateway.Tool t) {
        Map<String, Object> properties = new LinkedHashMap<>();
        t.parameters().forEach((name, description) -> properties.put(name, Map.of("type", "string", "description", description)));
        return Map.of("name", t.name(), "description", t.description(),
                "inputSchema", Map.of("type", "object", "properties", properties, "required", t.required()));
    }

    /**
     * Runs a tool. A handler failure or bad input is reported to the model as a tool error, like the other
     * gateways. One call at a time: Claude Code may send parallel calls, and the handlers (workspace edits,
     * test runs) expect to run in turn, as they do on the other gateways.
     */
    private synchronized Map<String, Object> call(JsonNode params) {
        String name = params.path("name").asString("");
        LlmGateway.Tool tool = tools.get(name);
        String text;
        boolean failed = false;
        if (tool == null) {
            text = "ERROR: unknown tool '" + name + "'";
            failed = true;
        } else {
            Map<String, String> args = new LinkedHashMap<>();
            params.path("arguments").properties().forEach(e -> args.put(e.getKey(),
                    e.getValue().isString() ? e.getValue().asString() : e.getValue().toString()));
            try {
                text = tool.handler().apply(args);
            } catch (RuntimeException e) {
                text = "ERROR: " + e.getMessage();
                failed = true;
            }
        }
        return Map.of("content", List.of(Map.of("type", "text", "text", text == null ? "" : text)), "isError", failed);
    }

    private static Map<String, Object> result(JsonNode id, Object result) {
        return Map.of("jsonrpc", "2.0", "id", id, "result", result);
    }

    private static Map<String, Object> error(JsonNode id, int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", Map.of("code", code, "message", message));
        return out;
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = Json.COMPACT.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
