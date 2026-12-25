package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.support.Json;
import com.acme.orchestrator.support.MavenRunner;
import com.acme.orchestrator.support.SurefireReports;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs the real test suite ({@code mvn test}) on an isolated copy of the
 * workspace and reads the Surefire XML reports. It then checks requirement
 * traceability: every requirement the implementation claims to satisfy must
 * map to tests that actually ran and passed in this execution.
 */
@Component
public class TestEngineer implements Agent {

    private final MavenRunner maven;

    public TestEngineer(MavenRunner maven) {
        this.maven = maven;
    }

    @Override
    public String name() {
        return "test-engineer";
    }

    @Override
    public AgentResult execute(AgentContext ctx) throws Exception {
        Path scratch = ctx.scratchDir();
        Workspace.deleteTree(scratch);
        Workspace.writeTree(ctx.files(), scratch);
        ctx.activity().note("tests", "Running the full test suite with Maven on " + ctx.files().size() + " files");
        MavenRunner.Result build = maven.run(scratch, 900, "test");

        SurefireReports.Summary results = SurefireReports.read(scratch);
        ctx.activity().note(results.failures() + results.errors() == 0 && build.ok() ? "tests" : "error",
                results.total() == 0 ? (build.ok() ? "Build OK, no tests ran" : "Build failed before tests ran")
                        : results.total() + " tests: " + results.passed() + " passed, "
                        + (results.failures() + results.errors()) + " failed, " + results.skipped() + " skipped");
        Map<String, String> outcomes = results.outcomes(); // "Class#method" -> PASSED/FAILED/SKIPPED
        ArrayNode failed = Json.array();
        results.failed().forEach(failed::add);
        int total = results.total();
        int failures = results.failures();
        int errors = results.errors();
        int skipped = results.skipped();
        if (total == 0 && !build.ok()) {
            failed.add("build failed before tests ran:\n" + build.outputTail());
            errors++;
        }

        // Requirement -> tests traceability, checked against this run's results.
        JsonNode trace = ctx.artifact("implementation").map(i -> i.path("traceability")).orElse(Json.object());
        ArrayNode acceptance = Json.array();
        List<String> unverified = new ArrayList<>();
        for (JsonNode req : ctx.artifact("spec").orElseThrow().path("requirements")) {
            String id = req.path("id").asString();
            List<String> tests = trace.path(id).valueStream().map(JsonNode::asString).toList();
            List<String> missingOrFailing = tests.stream().filter(t -> !passes(t, outcomes)).toList();
            boolean verified = !tests.isEmpty() && missingOrFailing.isEmpty();
            if (!verified) {
                unverified.add(id);
            }
            acceptance.add(Json.object().put("requirement", id).put("verified", verified)
                    .<ObjectNode>set("tests", Json.valueToTree(tests))
                    .set("notPassing", Json.valueToTree(missingOrFailing)));
        }

        ObjectNode report = Json.object();
        report.put("total", total);
        report.put("passed", total - failures - errors - skipped);
        report.put("failures", failures);
        report.put("errors", errors);
        report.put("skipped", skipped);
        report.put("durationMillis", build.millis());
        report.set("failed", failed);
        report.set("acceptance", acceptance);
        report.set("unverifiedRequirements", Json.valueToTree(unverified));
        report.set("testCases", Json.valueToTree(outcomes.keySet()));
        Workspace.deleteTree(scratch);
        return new AgentResult().artifact("testReport", report)
                .summary(total + " test(s): " + (total - failures - errors - skipped) + " passed, " + (failures + errors)
                        + " failed; " + (acceptance.size() - unverified.size()) + "/" + acceptance.size() + " requirements verified");
    }

    /**
     * Whether a traceability reference is proven by this run. {@code Class#method} names one test, which must have
     * passed. A bare {@code SimpleClassName} names a whole test class (its nested classes included), as in "WebLoginIT
     * passes unchanged": it must have run at least one passing test and none that failed. Skipped tests neither prove
     * nor disprove it, as in Maven. A name that matches no test that ran proves nothing.
     */
    static boolean passes(String ref, Map<String, String> outcomes) {
        if (ref == null || ref.isBlank()) {
            return false;
        }
        if (ref.contains("#")) {
            return "PASSED".equals(outcomes.get(ref));
        }
        List<String> results = outcomes.entrySet().stream()
                .filter(e -> e.getKey().startsWith(ref + "#") || e.getKey().startsWith(ref + "$"))
                .map(Map.Entry::getValue).toList();
        return results.contains("PASSED") && results.stream().allMatch(r -> "PASSED".equals(r) || "SKIPPED".equals(r));
    }
}
