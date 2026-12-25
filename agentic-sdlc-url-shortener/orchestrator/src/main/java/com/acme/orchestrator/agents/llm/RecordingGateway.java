package com.acme.orchestrator.agents.llm;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.agents.ActivityLog;
import com.acme.orchestrator.agents.Transcript;
import com.acme.orchestrator.support.Json;

/**
 * Wraps a provider's gateway and writes the exchange to the stage execution's {@link Transcript}: the request
 * (role prompt, brief, the tools offered), each tool call and its result, each turn's text and reasoning summary,
 * the reply and its usage, or the error. Works the same for every provider, because it sits above them.
 */
final class RecordingGateway implements LlmGateway {

    private final LlmGateway inner;
    private final String model;
    private final Transcript transcript;
    private final ActivityLog activity;

    RecordingGateway(LlmGateway inner, String model, ActivityLog activity) {
        this.inner = inner;
        this.model = model;
        this.activity = activity;
        this.transcript = activity.transcript();
    }

    @Override
    public <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens) {
        transcript.record("request", Map.of("model", model, "system", system, "brief", user, "replyShape", schema.getSimpleName()));
        try {
            Reply<T> reply = inner.ask(system, user, schema, maxTokens);
            if (reply.thinking() != null && !reply.thinking().isBlank()) {
                transcript.record("thinking", Map.of("turn", 1, "text", reply.thinking()));
                activity.note("thinking", reply.thinking().replace('\n', ' '));
            }
            transcript.record("reply", Map.of("model", reply.model(), "text", Json.MAPPER.writeValueAsString(reply.value()),
                    "inputTokens", reply.inputTokens(), "outputTokens", reply.outputTokens()));
            return reply;
        } catch (RuntimeException e) {
            transcript.record("error", Map.of("message", String.valueOf(e.getMessage())));
            throw e;
        }
    }

    @Override
    public ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns) {
        return runTools(system, user, tools, maxTurns, TurnListener.NONE);
    }

    @Override
    public ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns, TurnListener listener) {
        transcript.record("request", Map.of("model", model, "system", system, "brief", user,
                "tools", tools.stream().map(Tool::name).toList(), "maxTurns", maxTurns));
        List<Tool> recorded = tools.stream().map(t -> new Tool(t.name(), t.description(), t.parameters(), t.required(),
                args -> {
                    transcript.record("tool_call", Map.of("tool", t.name(), "args", new LinkedHashMap<>(args)));
                    try {
                        String result = t.handler().apply(args);
                        transcript.record("tool_result", Map.of("tool", t.name(), "text", result == null ? "" : result));
                        return result;
                    } catch (RuntimeException e) {
                        transcript.record("tool_result", Map.of("tool", t.name(), "text", "ERROR: " + e.getMessage()));
                        throw e;
                    }
                })).toList();
        TurnListener both = new TurnListener() {
            @Override
            public void onTurn(int turn, String text) {
                if (text != null && !text.isBlank()) {
                    transcript.record("turn", Map.of("turn", turn, "text", text));
                }
                listener.onTurn(turn, text);
            }

            @Override
            public void onThinking(int turn, String summary) {
                transcript.record("thinking", Map.of("turn", turn, "text", summary));
                listener.onThinking(turn, summary);
            }
        };
        try {
            ToolLoop loop = inner.runTools(system, user, recorded, maxTurns, both);
            transcript.record("done", Map.of("model", loop.model(), "text", loop.finalText() == null ? "" : loop.finalText(),
                    "turns", loop.turns(), "inputTokens", loop.inputTokens(), "outputTokens", loop.outputTokens(),
                    "cacheReadTokens", loop.cacheReadTokens(), "cacheWriteTokens", loop.cacheWriteTokens()));
            return loop;
        } catch (RuntimeException e) {
            transcript.record("error", Map.of("message", String.valueOf(e.getMessage())));
            throw e;
        }
    }
}
