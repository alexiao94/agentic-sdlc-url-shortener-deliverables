package com.acme.orchestrator.agents.llm;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the audit log records about a model call: the provider and model requested, the model that answered
 * (a provider can serve a fallback), tokens, and the hash of every prompt file the call was given.
 */
final class Provenance {

    private Provenance() {
    }

    static Map<String, String> of(ModelRouter.ModelRef ref, LlmGateway.Reply<?> reply, PromptLibrary.Composed prompt) {
        Map<String, String> out = base(ref, reply.model());
        out.put("tokens", "in=" + reply.inputTokens() + " out=" + reply.outputTokens());
        out.putAll(prompt.provenance());
        return out;
    }

    static Map<String, String> of(ModelRouter.ModelRef ref, LlmGateway.ToolLoop loop, PromptLibrary.Composed prompt) {
        Map<String, String> out = base(ref, loop.model());
        out.put("tokens", "in=" + loop.inputTokens() + " out=" + loop.outputTokens() + " cacheRead="
                + loop.cacheReadTokens() + " cacheWrite=" + loop.cacheWriteTokens());
        out.put("turns", String.valueOf(loop.turns()));
        out.putAll(prompt.provenance());
        return out;
    }

    private static Map<String, String> base(ModelRouter.ModelRef ref, String served) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("provider", ref.provider());
        out.put("requestedModel", ref.toString());
        out.put("model", served);
        return out;
    }
}
