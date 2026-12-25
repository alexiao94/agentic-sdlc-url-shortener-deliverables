package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import java.util.Locale;

import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/**
 * Derives the test plan from the acceptance criteria (runs in parallel with
 * design). Every criterion gets a planned case and a test level; the test
 * engineer later proves each requirement against real test results.
 */
@Component
public class TestPlanner implements Agent {

    @Override
    public String name() {
        return "test-planner";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        JsonNode spec = ctx.artifact("spec").orElseThrow();
        ArrayNode cases = Json.array();
        for (JsonNode req : spec.path("requirements")) {
            int i = 1;
            for (JsonNode ac : req.path("acceptance")) {
                String text = ac.asString();
                cases.add(Json.object()
                        .put("id", "TC-" + req.path("id").asString() + "-" + i++)
                        .put("requirement", req.path("id").asString())
                        .put("criterion", text)
                        .put("level", level(text)));
            }
        }
        ArrayNode nfrChecks = Json.array();
        spec.path("nonFunctional").forEach(n -> nfrChecks.add(Json.object().put("id", n.path("id").asString())
                .put("check", n.path("verification").asString("manual review"))));
        return new AgentResult()
                .artifact("testPlan", Json.object().<tools.jackson.databind.node.ObjectNode>set("cases", cases).set("nonFunctionalChecks", nfrChecks))
                .decision("Test strategy", "integration tests through the HTTP API on a real database, unit tests for pure logic",
                        "acceptance criteria are phrased as HTTP behaviour; mocking the database would hide SQL and migration defects",
                        java.util.List.of("mock-based controller tests only", "end-to-end tests against a deployed instance"))
                .summary(cases.size() + " planned test case(s) for " + spec.path("requirements").size() + " requirement(s)");
    }

    private static String level(String criterion) {
        String c = criterion.toLowerCase(Locale.ROOT);
        return c.contains("get ") || c.contains("post ") || c.contains("delete ") || c.contains("http") || c.contains("returns")
                ? "integration" : "unit";
    }
}
