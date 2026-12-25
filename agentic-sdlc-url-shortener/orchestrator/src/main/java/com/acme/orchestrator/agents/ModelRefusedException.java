package com.acme.orchestrator.agents;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The model's safety system declined the request (a {@code refusal} stop reason), after any server-side
 * fallback model also declined. Sending the same prompt again would be declined again and billed again,
 * so, like {@link AgentUnavailableException}, the coordinator does not retry it.
 *
 * <p>The message carries what the API reported (category, recommended retry model, tokens billed and the
 * per-attempt usage), so the audit log records why the attempt failed and what it cost.
 */
public class ModelRefusedException extends AgentUnavailableException {

    private final Map<String, String> details;

    public ModelRefusedException(Map<String, String> details) {
        super("model declined the request " + details);
        this.details = new LinkedHashMap<>(details);
    }

    /** category, explanation, recommendedModel, model, inputTokens, outputTokens, iterations (when reported). */
    public Map<String, String> details() {
        return details;
    }
}
