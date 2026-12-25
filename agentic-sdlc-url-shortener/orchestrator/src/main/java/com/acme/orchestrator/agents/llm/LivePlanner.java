package com.acme.orchestrator.agents.llm;

import java.util.List;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

/**
 * Live planner: decomposes the approved spec and design into implementation tasks with dependencies.
 *
 * <p>The plan is data, not instructions to itself: the {@code plan_valid} gate checks it (unique ids, known
 * dependencies, no cycles, every requirement delivered by a task), a human approves it, and then the
 * coordinator adds one stage per task to the workflow graph, in dependency order, before integration.
 */
@Component
public class LivePlanner implements Agent {

    /** Prompt: {@code prompts/planner.md}, followed by the scenario's conventions file. */
    static final String ROLE = "planner";

    private final ModelRouter models;
    private final PromptLibrary prompts;

    public LivePlanner(ModelRouter models, PromptLibrary prompts) {
        this.models = models;
        this.prompts = prompts;
    }

    @Override
    public String name() {
        return "planner-llm";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        String user = "Approved spec:\n" + PromptContext.artifact(ctx, "spec")
                + "\n\nApproved design:\n" + PromptContext.artifact(ctx, "design")
                + "\n\nTest plan:\n" + PromptContext.artifact(ctx, "testPlan")
                + "\n\nReviewer feedback on earlier plans:\n" + PromptContext.feedback(ctx)
                + "\n\nFiles in the project now:\n"
                + (ctx.files().isEmpty() ? "(none: new project)" : String.join("\n", ctx.files().keySet()));
        PromptLibrary.Composed prompt = prompts.compose(ROLE, ctx.scenario(), true);
        ModelRouter.ModelRef ref = models.resolve(ROLE, ctx);
        ctx.activity().note("model", "Asking " + ref + " to split the design into tasks");
        var reply = models.gateway(ref, ctx).ask(prompt.system(), user, Schemas.Plan.class, 16_000);
        ctx.activity().note("model", "Plan received: " + (reply.value().tasks() == null ? 0 : reply.value().tasks().size())
                + " task(s) [" + reply.usage() + "]");
        Schemas.Plan plan = reply.value();
        ObjectNode artifact = Json.object();
        artifact.put("summary", plan.summary() == null ? "" : plan.summary());
        artifact.set("tasks", Json.valueToTree(plan.tasks() == null ? List.of() : plan.tasks()));
        artifact.put("producedBy", "llm:" + reply.model());
        int n = plan.tasks() == null ? 0 : plan.tasks().size();
        return new AgentResult().artifact("plan", artifact).provenance(Provenance.of(ref, reply, prompt))
                .decision("Task decomposition", n + " task(s) in dependency order",
                        "model-drafted plan; checked by plan_valid and signed off by a human before any code is written",
                        List.of("one implementation step for the whole change"))
                .summary(n + " task(s) planned [" + reply.usage() + "]");
    }
}
