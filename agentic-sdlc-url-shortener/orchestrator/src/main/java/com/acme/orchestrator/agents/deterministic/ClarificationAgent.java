package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import java.util.List;

import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Inserted by re-planning when the spec has open questions. Packages the
 * questions with options, trade-offs and a recommended default for a human.
 * The stage always needs approval; the human's answers become an artifact
 * ({@code approval.clarification}) that the analyst consumes on its re-run.
 */
@Component
public class ClarificationAgent implements Agent {

    @Override
    public String name() {
        return "clarifier";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        JsonNode spec = ctx.artifact("spec").orElseThrow();
        ArrayNode questions = Json.array();
        for (JsonNode q : spec.path("openQuestions")) {
            ObjectNode item = (ObjectNode) q.deepCopy();
            item.set("evidence", Json.valueToTree(spec.path("ambiguity").valueStream()
                    .filter(i -> q.path("about").valueStream().anyMatch(t -> t.asString().equals(i.path("term").asString())))
                    .map(i -> i.path("term").asString() + ": " + i.path("problem").asString()).toList()));
            questions.add(item);
        }
        surfaceQuestions(spec).forEach(questions::add);
        ObjectNode request = Json.object();
        request.set("openQuestions", questions);
        request.put("instructions", "Answer each question with an option id. The recommended option is the default if "
                + "you approve without answers.");
        return new AgentResult().artifact("clarificationRequest", request)
                .summary(questions.size() + " question(s) prepared for the product owner");
    }

    /**
     * Each user-facing surface is built only if its users need it, and the analyst must say why (gate
     * {@code surfaces_declared}). A surface it gave no reason for becomes a question of its own, never bundled
     * with authentication or anything else; a spec that names no surfaces gets one general question. The
     * recommended answer builds only what is needed.
     */
    static ArrayNode surfaceQuestions(JsonNode spec) {
        ArrayNode out = Json.array();
        if (!spec.path("openQuestions").isEmpty() || spec.path("requirements").isEmpty()) {
            return out;
        }
        JsonNode surfaces = spec.path("surfaces");
        if (!surfaces.isArray() || surfaces.isEmpty()) {
            out.add(question("SURFACE", "Who will use the product, and do they need a web interface?", List.of(
                    option("SURFACE-A", "Developers integrating with it: API only",
                            "Smallest scope; anyone who does not write code cannot use it."),
                    option("SURFACE-B", "Also people in a browser: API plus a web interface",
                            "More to build and test (pages, accessibility, browser security); usable without writing code.")),
                    "SURFACE-A"));
            return out;
        }
        for (JsonNode s : surfaces) {
            if (com.acme.orchestrator.engine.GateEvaluator.assumed(s.path("basis").asString(""))) {
                String kind = s.path("kind").asString("surface");
                String audience = s.path("audience").asString("its users");
                String id = "SURFACE-" + kind.toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]+", "-");
                out.add(question(id, "Do " + audience + " need a " + kind + " interface?", List.of(
                        option(id + "-A", "No, leave it out",
                                "Smaller scope; " + audience + " cannot use the product this way."),
                        option(id + "-B", "Yes, they need it",
                                "More to build, test and secure; " + audience + " can use the product through it.")), id + "-A"));
            }
        }
        return out;
    }

    private static ObjectNode question(String id, String text, List<ObjectNode> options, String recommended) {
        ObjectNode q = Json.object();
        q.put("id", id);
        q.put("question", text);
        q.set("about", Json.array().add("user-facing surface"));
        ArrayNode opts = Json.array();
        options.forEach(opts::add);
        q.set("options", opts);
        q.put("recommended", recommended);
        q.set("evidence", Json.array().add("The analyst could not say whether anyone needs this surface."));
        return q;
    }

    private static ObjectNode option(String id, String label, String impact) {
        ObjectNode o = Json.object();
        o.put("id", id);
        o.put("label", label);
        o.put("impact", impact);
        return o;
    }
}
