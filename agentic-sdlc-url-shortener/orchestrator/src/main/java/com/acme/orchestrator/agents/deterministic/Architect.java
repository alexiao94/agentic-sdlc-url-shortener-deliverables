package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import java.util.ArrayList;
import java.util.List;

import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Architecture and design: components, API contract, data model, ADR-style
 * decisions and the risk register. In offline mode the design content is a
 * recorded replay fixture; the live architect ({@code architect-llm})
 * produces it from the spec and the code. Either way the traceability from
 * every requirement to the design elements that realise it is computed here
 * against the current spec, so a changed spec (e.g. an amendment) is checked
 * again.
 */
@Component
public class Architect implements Agent {

    @Override
    public String name() {
        return "architect";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        return assemble(ctx, ctx.replay("design"), new AgentResult());
    }

    /** Builds the design artifact from design content and checks it covers the current spec. */
    public static AgentResult assemble(AgentContext ctx, JsonNode content, AgentResult result) {
        JsonNode spec = ctx.artifact("spec").orElseThrow();
        ObjectNode design = Json.object();
        design.set("components", content.path("components"));
        design.set("apiContract", content.path("apiContract"));
        design.set("dataModel", content.path("dataModel"));
        design.set("decisions", content.path("decisions"));
        design.set("risks", content.path("risks"));
        ctx.artifact("impact").ifPresent(impact -> design.set("basedOnImpact", Json.object()
                .put("risk", impact.path("risk").asString())
                .set("impactedClasses", Json.valueToTree(impact.path("impacted").valueStream()
                        .map(i -> i.path("class").asString()).toList()))));

        ArrayNode matrix = Json.array();
        List<String> uncovered = new ArrayList<>();
        for (JsonNode req : spec.path("requirements")) {
            String id = req.path("id").asString();
            List<String> by = content.path("components").valueStream()
                    .filter(c -> c.path("realizes").valueStream().anyMatch(r -> r.asString().equals(id)))
                    .map(c -> c.path("name").asString()).toList();
            matrix.add(Json.object().put("requirement", id).set("realizedBy", Json.valueToTree(by)));
            if (by.isEmpty()) {
                uncovered.add(id);
            }
        }
        design.set("traceability", Json.object().<ObjectNode>set("matrix", matrix).set("uncovered", Json.valueToTree(uncovered)));
        design.put("specVersionHash", Json.hash(spec).substring(0, 12));

        result.artifact("design", design);
        for (JsonNode d : content.path("decisions")) {
            result.decision(d.path("topic").asString(), d.path("choice").asString(), d.path("rationale").asString(),
                    d.path("alternatives").valueStream().map(JsonNode::asString).toList());
        }
        return result.summary(content.path("components").size() + " component(s), " + content.path("decisions").size()
                + " decision(s), " + content.path("risks").size() + " risk(s); uncovered requirements: " + uncovered);
    }
}
