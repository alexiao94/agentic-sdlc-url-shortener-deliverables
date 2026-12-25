package com.acme.orchestrator.agents.llm;

import java.util.List;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.agents.deterministic.AmbiguityDetector;
import com.acme.orchestrator.agents.deterministic.RequirementsAnalyst;
import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Live requirements analyst. Turns the raw request (plus reviewer amendments and clarification
 * answers) into a testable spec, or into clarification questions when the request cannot be built
 * without a human decision. Same artifact shape and gates as the replay analyst.
 */
@Component
public class LiveRequirementsAnalyst implements Agent {

    /** Prompt: {@code prompts/requirements-analyst.md}. Settles WHAT to build, so it does not get the tech conventions. */
    static final String ROLE = "requirements-analyst";

    private final ModelRouter models;
    private final PromptLibrary prompts;

    public LiveRequirementsAnalyst(ModelRouter models, PromptLibrary prompts) {
        this.models = models;
        this.prompts = prompts;
    }

    @Override
    public String name() {
        return "requirements-analyst-llm";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        StringBuilder user = new StringBuilder("Stakeholder request:\n").append(ctx.scenario().requirement());
        ctx.amendments().forEach(a -> user.append("\n\nReviewer amendment (mandatory): ").append(a));
        ctx.artifact("approval.clarification").ifPresent(a -> user.append("\n\nThe product owner answered the "
                + "clarification questions (option ids; empty means 'use the recommended options'): ")
                .append(a.path("answers")).append("\nTheir comment, which states their intent: ")
                .append(a.path("comment").asString("")).append("\nQuestions that were asked: ")
                .append(ctx.artifact("clarificationRequest").map(r -> r.path("openQuestions").toString())
                        .orElse(ctx.artifact("spec").map(s -> s.path("openQuestions").toString()).orElse("[]"))));
        ctx.feedback().stream().filter(f -> !f.startsWith(com.acme.orchestrator.agents.AgentContext.AMENDMENT_PREFIX))
                .forEach(f -> user.append("\n\nYour previous attempt was rejected; address this: ").append(f));
        if (!ctx.files().isEmpty()) {
            user.append("\n\nThe existing codebase has these files (for context; you do not design here):\n")
                    .append(String.join("\n", ctx.files().keySet()));
        }

        PromptLibrary.Composed prompt = prompts.compose(ROLE, ctx.scenario(), false);
        ModelRouter.ModelRef ref = models.resolve(ROLE, ctx);
        ctx.activity().note("model", "Asking " + ref + " to turn the request into a specification");
        var reply = models.gateway(ref, ctx).ask(prompt.system(), user.toString(), Schemas.Spec.class, 16_000);
        ctx.activity().note("model", "Specification received: " + (reply.value().requirements() == null ? 0
                : reply.value().requirements().size()) + " requirement(s) [" + reply.usage() + "]");
        Schemas.Spec s = reply.value();
        ArrayNode reqs = (ArrayNode) Json.valueToTree(s.requirements() == null ? List.of() : s.requirements());
        ObjectNode spec = Json.object();
        spec.put("title", ctx.scenario().title());
        spec.put("source", ctx.scenario().requirement().strip());
        spec.put("producedBy", "llm:" + reply.model());
        spec.put("ambiguityScore", Math.round(AmbiguityDetector.score(ctx.scenario().requirement()) * 100) / 100.0);
        spec.set("ambiguity", Json.valueToTree(AmbiguityDetector.analyze(ctx.scenario().requirement())));
        spec.set("openQuestions", Json.valueToTree(s.openQuestions() == null ? List.of() : s.openQuestions()));
        spec.set("requirements", reqs);
        spec.set("nonFunctional", Json.valueToTree(s.nonFunctional() == null ? List.of() : s.nonFunctional()));
        spec.set("assumptions", Json.valueToTree(s.assumptions() == null ? List.of() : s.assumptions()));
        spec.set("outOfScope", Json.valueToTree(s.outOfScope() == null ? List.of() : s.outOfScope()));
        spec.set("surfaces", Json.valueToTree(s.surfaces() == null ? List.of() : s.surfaces()));
        spec.set("keywords", Json.valueToTree(s.keywords() == null ? List.of() : s.keywords()));
        spec.set("clarificationAnswers", ctx.artifact("approval.clarification")
                .map(a -> a.path("answers")).orElse(Json.object()));
        spec.set("quality", RequirementsAnalyst.quality(reqs, spec.path("nonFunctional")));
        return new AgentResult().artifact("spec", spec).provenance(Provenance.of(ref, reply, prompt))
                .decision("Requirement interpretation", "model-drafted spec, pending human sign-off",
                        "live analysis of the request; validated by spec_complete, no_open_questions and surfaces_declared",
                        List.of("recorded replay spec"))
                .summary(reqs.size() + " requirement(s), " + spec.path("openQuestions").size()
                        + " open question(s) [" + reply.usage() + "]");
    }
}
