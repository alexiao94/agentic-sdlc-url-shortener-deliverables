package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Turns the raw requirement into a normalised, testable specification.
 *
 * <p>The ambiguity analysis, clarification handling, amendment merging and
 * spec validation are computed. The requirement decomposition itself is
 * taken from the scenario's replay fixtures in offline mode, a reviewed output kept
 * so demos are reproducible. The live analyst ({@code requirements-analyst-llm})
 * replaces this agent behind the same {@link Agent} contract.
 *
 * <p>If the requirement is ambiguous and the questions are unanswered, the
 * spec carries {@code openQuestions}; the {@code no_open_questions} gate then
 * fails and the workflow re-plans by inserting a human clarification stage.
 */
@Component
public class RequirementsAnalyst implements Agent {

    @Override
    public String name() {
        return "requirements-analyst";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        String text = ctx.scenario().requirement();
        JsonNode pb = ctx.replay("requirements");
        var issues = AmbiguityDetector.analyze(text);
        Map<String, String> answers = new java.util.LinkedHashMap<>(answers(ctx));
        if (ctx.artifact("approval.clarification").isPresent()) {
            // Approved without an explicit answer: the recommended option is the recorded default.
            for (JsonNode q : pb.path("clarifications")) {
                answers.putIfAbsent(q.path("id").asString(), q.path("recommended").asString());
            }
        }

        ObjectNode spec = Json.object();
        spec.put("title", ctx.scenario().title());
        spec.put("source", text.strip());
        spec.put("ambiguityScore", Math.round(AmbiguityDetector.score(text) * 100) / 100.0);
        spec.set("ambiguity", Json.valueToTree(issues));

        ArrayNode open = Json.array();
        for (JsonNode q : pb.path("clarifications")) {
            if (!answers.containsKey(q.path("id").asString())) {
                open.add(q);
            }
        }
        spec.set("openQuestions", open);
        AgentResult result = new AgentResult();
        if (!open.isEmpty()) {
            spec.set("requirements", Json.array());
            return result.artifact("spec", spec)
                    .summary(issues.size() + " ambiguity issue(s); " + open.size() + " question(s) need a human answer");
        }

        ArrayNode reqs = Json.array();
        pb.path("spec").path("requirements").forEach(reqs::add);
        // Requirements contributed by the options the human chose.
        for (JsonNode q : pb.path("clarifications")) {
            String chosen = answers.get(q.path("id").asString());
            for (JsonNode opt : q.path("options")) {
                if (opt.path("id").asString().equals(chosen)) {
                    opt.path("requirements").forEach(reqs::add);
                    result.decision(q.path("question").asString(), opt.path("label").asString(),
                            "chosen by the product owner at the clarification checkpoint", otherLabels(q, chosen));
                }
            }
        }
        // Amendments raised by reviewers become first-class, traceable requirements.
        int n = 1;
        for (String amendment : ctx.amendments()) {
            ObjectNode r = Json.object();
            r.put("id", "AMD-" + n++);
            r.put("type", "functional");
            r.put("priority", "must");
            r.put("statement", amendment);
            r.put("origin", "reviewer amendment");
            r.set("acceptance", Json.array().add(amendment));
            reqs.add(r);
        }
        spec.set("requirements", reqs);
        spec.set("nonFunctional", pb.path("spec").path("nonFunctional"));
        spec.set("assumptions", pb.path("spec").path("assumptions"));
        spec.set("outOfScope", pb.path("spec").path("outOfScope"));
        spec.set("keywords", pb.path("spec").path("keywords"));
        spec.set("clarificationAnswers", Json.valueToTree(answers));
        spec.set("quality", quality(reqs, pb.path("spec").path("nonFunctional")));
        return result.artifact("spec", spec)
                .summary(reqs.size() + " requirement(s), " + issues.size() + " ambiguity issue(s) resolved by assumptions"
                        + (answers.isEmpty() ? "" : " and " + answers.size() + " clarification answer(s)"));
    }

    private static Map<String, String> answers(AgentContext ctx) {
        return ctx.artifact("approval.clarification")
                .map(a -> Json.MAPPER.convertValue(a.path("answers"), new tools.jackson.core.type.TypeReference<Map<String, String>>() {
                }))
                .orElse(Map.of());
    }

    private static List<String> otherLabels(JsonNode q, String chosen) {
        List<String> out = new ArrayList<>();
        q.path("options").forEach(o -> {
            if (!o.path("id").asString().equals(chosen)) {
                out.add(o.path("label").asString());
            }
        });
        return out;
    }

    /** Spec quality report: testability and quantification of every item. */
    public static ObjectNode quality(ArrayNode reqs, JsonNode nfrs) {
        ObjectNode q = Json.object();
        ArrayNode warnings = Json.array();
        for (JsonNode r : reqs) {
            if (r.path("acceptance").isEmpty()) {
                warnings.add(r.path("id").asString() + " has no acceptance criteria");
            }
        }
        for (JsonNode nfr : nfrs) {
            if (!nfr.path("target").isString() || nfr.path("target").asString().isBlank()) {
                warnings.add(nfr.path("id").asString() + " is not quantified");
            }
        }
        q.put("requirements", reqs.size());
        q.put("acceptanceCriteria", reqs.valueStream().mapToInt(r -> r.path("acceptance").size()).sum());
        q.set("warnings", warnings);
        return q;
    }
}
