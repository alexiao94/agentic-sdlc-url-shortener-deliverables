package com.acme.orchestrator.agents;

/**
 * An agent performs one kind of SDLC work. Autonomy boundary: an agent can
 * read the workspace and the context, and returns artifacts plus a proposed
 * ChangeSet. It cannot write files, approve anything, or change the plan;
 * the coordinator does those under policy and human control.
 */
public interface Agent {

    String name();

    AgentResult execute(AgentContext ctx) throws Exception;
}
