package com.acme.orchestrator.agents;

/**
 * The agent cannot work at all in this environment (e.g. no model credentials). Retrying cannot help,
 * so the coordinator skips the remaining attempts and goes straight to the stage's fallback agent.
 */
public class AgentUnavailableException extends RuntimeException {

    public AgentUnavailableException(String message) {
        super(message);
    }
}
