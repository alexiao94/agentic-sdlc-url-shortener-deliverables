package com.acme.orchestrator.agents.llm;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Seam between live agents and the model provider, so agents can be tested with a scripted model. */
public interface LlmGateway {

    /** One request whose reply is constrained to the JSON schema of {@code schema}. */
    <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens);

    /**
     * An agent loop: the model calls {@code tools} (run in-process by their handlers) until it ends its turn,
     * at most {@code maxTurns} model turns. A refusal or an exhausted turn budget fails the call.
     */
    default ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns) {
        throw new UnsupportedOperationException("this gateway does not run tool loops");
    }

    /** The same loop, telling {@code listener} what the model says on each turn (its notes between tool calls). */
    default ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns, TurnListener listener) {
        return runTools(system, user, tools, maxTurns);
    }

    /** Called after each model turn with the text the model wrote on it (may be blank). */
    @FunctionalInterface
    interface TurnListener {
        TurnListener NONE = (turn, text) -> { };

        void onTurn(int turn, String text);

        /**
         * A summary of the model's reasoning on a turn, where the provider returns one (the raw reasoning never
         * is). Called before {@link #onTurn} for the same turn.
         */
        default void onThinking(int turn, String summary) {
        }
    }

    /**
     * A typed reply plus what it cost, for the audit trail; {@code thinking} is the provider's summary of the
     * model's reasoning, empty when it returns none.
     */
    record Reply<T>(T value, String model, long inputTokens, long outputTokens, String thinking) {
        public Reply(T value, String model, long inputTokens, long outputTokens) {
            this(value, model, inputTokens, outputTokens, "");
        }

        public String usage() {
            return model + " in=" + inputTokens + " out=" + outputTokens;
        }
    }

    /**
     * A tool the model may call. Every parameter is a string; {@code handler} receives them by name and
     * returns the text the model sees. A handler never throws for bad input: it returns the problem.
     */
    record Tool(String name, String description, Map<String, String> parameters, List<String> required,
                Function<Map<String, String>, String> handler) {
    }

    /**
     * How an agent loop ended: the model's last text, and what the whole loop cost. {@code inputTokens} are the
     * uncached input tokens; prompt-cache reads and writes are counted separately (they bill differently).
     */
    record ToolLoop(String finalText, String model, long inputTokens, long outputTokens, int turns,
                    long cacheReadTokens, long cacheWriteTokens) {
        public ToolLoop(String finalText, String model, long inputTokens, long outputTokens, int turns) {
            this(finalText, model, inputTokens, outputTokens, turns, 0, 0);
        }

        public String usage() {
            return model + " in=" + inputTokens + " out=" + outputTokens + " cacheRead=" + cacheReadTokens
                    + " cacheWrite=" + cacheWriteTokens + " turns=" + turns;
        }
    }
}
