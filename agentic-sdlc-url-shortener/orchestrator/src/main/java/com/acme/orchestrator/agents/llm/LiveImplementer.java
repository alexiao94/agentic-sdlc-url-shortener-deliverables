package com.acme.orchestrator.agents.llm;

import java.util.List;
import java.util.Optional;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.governance.PolicyEngine;
import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.support.Json;
import com.acme.orchestrator.support.MavenRunner;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Live implementation agent: a tool-using loop that reads the code, writes files and runs the tests itself
 * until its work compiles and passes, then reports what it did.
 *
 * <p>It runs in one of two modes, chosen by the stage:
 * <ul>
 *   <li><b>Task</b> (stages {@code task-<id>}, added from the approved plan): implement that one task.</li>
 *   <li><b>Integration</b> (the {@code implement} stage): make the whole change correct, run the full suite,
 *       fix what the gates or reviewers reported, and map every requirement to the tests that prove it.
 *       Without a plan this mode builds the whole change.</li>
 * </ul>
 *
 * <p>Controlled autonomy: every write passes the policy engine before it happens ({@link WorkspaceTools}),
 * the work happens on a private copy, and the result is a ChangeSet the coordinator checks again, applies,
 * compiles and puts through verify, security review and human approval.
 */
@Component
public class LiveImplementer implements Agent {

    /** Prompt: {@code prompts/implementer.md}, followed by the scenario's conventions file. */
    static final String ROLE = "implementer";
    public static final String TASK_STAGE_PREFIX = "task-";
    static final int TASK_TURNS = 40;
    static final int INTEGRATION_TURNS = 60;

    private final ModelRouter models;
    private final PromptLibrary prompts;
    private final PolicyEngine policy;
    private final MavenRunner maven;

    public LiveImplementer(ModelRouter models, PromptLibrary prompts, PolicyEngine policy, MavenRunner maven) {
        this.models = models;
        this.prompts = prompts;
        this.policy = policy;
        this.maven = maven;
    }

    @Override
    public String name() {
        return "implementer-llm";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        Optional<JsonNode> task = task(ctx);
        boolean integration = task.isEmpty();
        try (WorkspaceTools tools = new WorkspaceTools(ctx, name(), policy, maven)) {
            PromptLibrary.Composed prompt = prompts.compose(ROLE, ctx.scenario(), true);
            String brief = integration ? integrationBrief(ctx) : taskBrief(ctx, task.get());
            ModelRouter.ModelRef ref = models.resolve(ROLE, ctx);
            ctx.activity().note("model", (integration ? "Integration pass" : "Task " + task.get().path("id").asString()
                    + ": " + task.get().path("title").asString()) + " - working with " + ref);
            LlmGateway.ToolLoop loop = models.gateway(ref, ctx).runTools(prompt.system(), brief,
                    ToolActivity.wrap(tools.tools(integration), ctx.activity()),
                    integration ? INTEGRATION_TURNS : TASK_TURNS, ToolActivity.narration(ctx.activity()));
            ctx.activity().note("model", "Model done after " + loop.turns() + " turn(s), " + tools.testRuns()
                    + " test run(s)");
            if (!tools.finished()) {
                throw new IllegalStateException("the agent ended without calling finish; last message: "
                        + abbreviate(loop.finalText()));
            }
            ChangeSet changes = tools.changes();
            if (!integration && changes.isEmpty()) {
                throw new IllegalStateException("task " + task.get().path("id").asString() + " produced no file changes");
            }
            ObjectNode artifact = Json.object();
            artifact.put("attempt", ctx.execution());
            artifact.put("note", tools.summary());
            artifact.put("producedBy", "llm");
            artifact.put("usage", loop.usage());
            artifact.put("testRuns", tools.testRuns());
            artifact.set("feedbackAddressed", Json.valueToTree(ctx.feedback()));
            artifact.set("files", Json.valueToTree(changes.changes().stream()
                    .map(c -> (c.isCreate() ? "A " : c.isDelete() ? "D " : "M ") + c.path()).toList()));
            artifact.set("needsApproval", Json.valueToTree(tools.approvalNotes()));
            String key;
            if (integration) {
                artifact.set("traceability", tools.traceability());
                key = "implementation";
            } else {
                artifact.put("task", task.get().path("id").asString());
                key = "task." + task.get().path("id").asString();
            }
            return new AgentResult().artifact(key, artifact).changes(changes).provenance(Provenance.of(ref, loop, prompt))
                    .summary((integration ? "integration" : "task " + task.get().path("id").asString()) + ": "
                            + changes.changes().size() + " file change(s), " + tools.testRuns() + " test run(s) - "
                            + abbreviate(tools.summary()) + " [" + loop.usage() + "]");
        }
    }

    /** The plan task this stage implements, if it is a task stage. */
    static Optional<JsonNode> task(AgentContext ctx) {
        if (!ctx.stage().startsWith(TASK_STAGE_PREFIX)) {
            return Optional.empty();
        }
        String id = ctx.stage().substring(TASK_STAGE_PREFIX.length());
        return ctx.artifact("plan").flatMap(p -> p.path("tasks").valueStream()
                .filter(t -> t.path("id").asString().equals(id)).findFirst());
    }

    static String taskBrief(AgentContext ctx, JsonNode task) {
        StringBuilder sb = new StringBuilder();
        sb.append("Implement ONE task of the approved plan: ").append(task.path("id").asString()).append(" - ")
                .append(task.path("title").asString()).append("\n\n").append(task.path("description").asString())
                .append("\n\nRequirements it delivers: ").append(task.path("requirements"))
                .append("\nFiles it is expected to touch: ").append(task.path("files"))
                .append("\n\nThe whole plan (other tasks are done by other runs of you, in dependency order; do not do "
                        + "their work):\n").append(planOutline(ctx))
                .append("\n\nWhen this task's code compiles and its tests pass, call finish.\n\n");
        appendContext(ctx, sb);
        return sb.toString();
    }

    static String integrationBrief(AgentContext ctx) {
        StringBuilder sb = new StringBuilder();
        if (ctx.artifact("plan").isPresent()) {
            sb.append("Every task of the approved plan has been implemented:\n").append(planOutline(ctx)).append("\n\n")
                    .append("Make the complete change correct: run the full test suite, fix what fails, add any missing "
                            + "test so that EVERY requirement of the spec is proven by at least one test, and fix every "
                            + "item reported below.");
        } else {
            sb.append("Implement the approved design completely, with tests that prove every requirement of the spec.");
        }
        sb.append(" Then call finish with traceability covering every requirement id of the spec.\n\n");
        appendContext(ctx, sb);
        return sb.toString();
    }

    private static void appendContext(AgentContext ctx, StringBuilder sb) {
        sb.append(PromptContext.feedback(ctx))
                .append("\n\nApproved spec:\n").append(PromptContext.artifact(ctx, "spec"))
                .append("\n\nApproved design:\n").append(PromptContext.artifact(ctx, "design"))
                .append("\n\nTest plan:\n").append(PromptContext.artifact(ctx, "testPlan"))
                .append("\n\nImpact analysis:\n").append(PromptContext.artifact(ctx, "impact"))
                .append("\n\nFiles in the project now (read them with read_file):\n")
                .append(ctx.files().isEmpty() ? "(none: new project)" : String.join("\n", ctx.files().keySet()));
    }

    private static String planOutline(AgentContext ctx) {
        return ctx.artifact("plan").map(p -> p.path("tasks").valueStream()
                        .map(t -> "- " + t.path("id").asString() + " " + t.path("title").asString()
                                + " (after " + t.path("dependsOn") + ")")
                        .reduce((a, b) -> a + "\n" + b).orElse("(no tasks)"))
                .orElse("(no plan)");
    }

    private static String abbreviate(String s) {
        String one = s == null ? "" : s.replace('\n', ' ').strip();
        return one.length() > 300 ? one.substring(0, 297) + "..." : one;
    }

    /** Model-supplied paths are untrusted: relative, forward slashes, no traversal (policy re-checks scope). */
    static String normalise(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("empty file path in model output");
        }
        String p = raw.strip().replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        if (p.startsWith("/") || p.contains(":") || List.of(p.split("/")).contains("..")) {
            throw new IllegalStateException("unsafe file path in model output: " + raw);
        }
        return p;
    }
}
