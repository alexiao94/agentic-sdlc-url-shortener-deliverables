package com.acme.orchestrator.agents.deterministic;

import java.nio.file.Path;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.release.PullRequests;
import com.acme.orchestrator.support.CommandRunner;
import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

/**
 * The last checkpoint of a pull-request release. Publishes the pull request the release opened, with its CI
 * state, as this stage's output; the stage always waits for a decision, and that decision is made on GitHub:
 * merging the PR approves it, closing it rejects it (recorded by the pull request watcher, with the GitHub
 * user as the approver). Nothing here merges anything.
 */
@Component
public class MergeGate implements Agent {

    /** Settings key prefix under which the coordinator exposes what promotion did. */
    public static final String PROMOTION = "promotion.";

    private final CommandRunner commands;

    public MergeGate() {
        this(CommandRunner.SYSTEM);
    }

    MergeGate(CommandRunner commands) {
        this.commands = commands;
    }

    @Override
    public String name() {
        return "merge-gate";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        String url = ctx.settings().get(PROMOTION + "url");
        ObjectNode pr = Json.object();
        if (url == null) {
            pr.put("note", "This release was not proposed as a pull request; nothing to merge.");
            return new AgentResult().artifact("pullRequest", pr).summary("no pull request to wait for");
        }
        pr.put("url", url);
        pr.put("number", ctx.settings().getOrDefault(PROMOTION + "number", ""));
        pr.put("branch", ctx.settings().getOrDefault(PROMOTION + "branch", ""));
        pr.put("base", ctx.settings().getOrDefault(PROMOTION + "base", ""));
        pr.put("commit", ctx.settings().getOrDefault(PROMOTION + "commit", ""));
        pr.put("decidedOn", "GitHub");
        pr.put("instructions", "Review the pull request on GitHub and merge it when CI is green: the run then completes "
                + "and the deploy workflow ships it. Close it to stop the release.");
        try {
            PullRequests.Status s = new PullRequests(commands, Path.of(".")).view(url);
            pr.put("state", s.state());
            pr.put("checks", s.checks());
            ctx.activity().note("read", "Pull request #" + s.number() + " is " + s.state().toLowerCase()
                    + ", CI " + s.checks());
        } catch (RuntimeException e) {
            pr.put("state", "unknown");
            pr.put("checks", "unknown");
            ctx.activity().note("error", "Could not read the pull request from GitHub: " + e.getMessage());
        }
        return new AgentResult().artifact("pullRequest", pr)
                .summary("waiting for " + url + " to be merged on GitHub");
    }
}
