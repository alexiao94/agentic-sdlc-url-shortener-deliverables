package com.acme.orchestrator.agents.llm;

import java.util.List;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.agents.deterministic.Architect;
import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;

/**
 * Live architect: designs the change from the approved spec, the impact analysis and the current
 * production code. Its design goes through the same coverage gate ({@code design_covers_spec}) and
 * human sign-off as the offline design.
 */
@Component
public class LiveArchitect implements Agent {

    /** Prompt: {@code prompts/architect.md}, followed by the scenario's conventions file. */
    static final String ROLE = "architect";

    private final ModelRouter models;
    private final PromptLibrary prompts;

    public LiveArchitect(ModelRouter models, PromptLibrary prompts) {
        this.models = models;
        this.prompts = prompts;
    }

    @Override
    public String name() {
        return "architect-llm";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        String user = "Approved spec:\n" + PromptContext.artifact(ctx, "spec")
                + "\n\nImpact analysis of the current code:\n" + PromptContext.artifact(ctx, "impact")
                + "\n\nReviewer feedback on earlier designs:\n" + PromptContext.feedback(ctx)
                + "\n\nCurrent production code:\n" + PromptContext.sources(ctx.files(), List.of("src/test/", "docs/"));
        PromptLibrary.Composed prompt = prompts.compose(ROLE, ctx.scenario(), true);
        ModelRouter.ModelRef ref = models.resolve(ROLE, ctx);
        ctx.activity().note("model", "Asking " + ref + " for a design (" + ctx.files().size() + " existing files as context)");
        var reply = models.gateway(ref, ctx).ask(prompt.system(), user, Schemas.Design.class, 16_000);
        ctx.activity().note("model", "Design received: " + (reply.value().components() == null ? 0
                : reply.value().components().size()) + " component(s) [" + reply.usage() + "]");
        AgentResult result = Architect.assemble(ctx, Json.valueToTree(reply.value()),
                new AgentResult().provenance(Provenance.of(ref, reply, prompt)));
        return result.summary(result.summary() + " [" + reply.usage() + "]");
    }
}
