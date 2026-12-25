package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.agents.Promoting;

import java.nio.file.Path;
import java.util.Map;

import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Release readiness: evaluates an explicit checklist over the evidence
 * produced upstream and drafts release notes and a rollback plan. Once a human
 * approves this stage, the coordinator promotes the workspace to the target
 * (see {@link Promoting}).
 */
@Component
public class ReleaseManager implements Agent, Promoting {

    @Override
    public String name() {
        return "release-manager";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        JsonNode spec = ctx.artifact("spec").orElseThrow();
        JsonNode tests = ctx.artifact("testReport").orElseThrow();
        JsonNode security = ctx.artifact("securityReport").orElseThrow();
        JsonNode design = ctx.artifact("design").orElse(Json.object());
        Map<String, String> baseline = Workspace.tree(Path.of(ctx.settings().get("baselineDir")));
        Map<String, String> current = new java.util.TreeMap<>(ctx.files());
        Workspace.DiffSummary diff = Workspace.diff(baseline, current);

        ArrayNode checks = Json.array();
        check(checks, "requirements-clear", spec.path("openQuestions").isEmpty(), "no open clarification questions");
        check(checks, "design-covers-requirements", design.path("traceability").path("uncovered").isEmpty(),
                "uncovered: " + design.path("traceability").path("uncovered"));
        check(checks, "tests-green", tests.path("failures").asInt() + tests.path("errors").asInt() == 0
                && tests.path("total").asInt() > 0, tests.path("passed").asInt() + "/" + tests.path("total").asInt() + " passed");
        check(checks, "requirements-verified", tests.path("unverifiedRequirements").isEmpty(),
                "unverified: " + tests.path("unverifiedRequirements"));
        check(checks, "security-clean", security.path("blocking").asInt() == 0,
                security.path("blocking").asInt() + " blocking finding(s)");
        check(checks, "docs-generated", current.containsKey("docs/API.md") && current.containsKey("docs/CHANGELOG.md"),
                "docs/API.md, docs/CHANGELOG.md");
        check(checks, "has-changes", diff.filesChanged() > 0, diff.filesChanged() + " file(s) changed");
        boolean newMigration = diff.added().stream().anyMatch(p -> p.startsWith("src/main/resources/db/migration/"));
        boolean migrationApproved = migrationApproved(ctx);
        check(checks, "schema-change-approved", !newMigration || migrationApproved,
                newMigration ? "new migration; owner approval " + (migrationApproved ? "recorded" : "MISSING") : "no schema change");
        String oldVersion = DocumentationWriter.version(baseline.getOrDefault("pom.xml", ""));
        String newVersion = DocumentationWriter.version(current.getOrDefault("pom.xml", ""));
        // A new service may start from the platform template (README, Dockerfile, CI): its first release has no
        // earlier version to bump from.
        boolean firstRelease = !baseline.containsKey("pom.xml");
        check(checks, "version-bumped", firstRelease || !oldVersion.equals(newVersion),
                (firstRelease ? "first release" : oldVersion) + " -> " + newVersion);

        ObjectNode readiness = Json.object();
        readiness.set("checks", checks);
        readiness.put("version", newVersion);
        readiness.set("diff", Json.object().put("filesChanged", diff.filesChanged()).put("linesAdded", diff.linesAdded())
                .put("linesRemoved", diff.linesRemoved()).<ObjectNode>set("added", Json.valueToTree(diff.added()))
                .<ObjectNode>set("modified", Json.valueToTree(diff.modified())).set("deleted", Json.valueToTree(diff.deleted())));
        readiness.set("risks", design.path("risks"));
        readiness.put("rollbackPlan", rollbackPlan(firstRelease, newMigration, oldVersion));
        StringBuilder notes = new StringBuilder("Release " + newVersion + ": " + spec.path("title").asString() + "\n");
        spec.path("requirements").forEach(r -> notes.append("- ").append(r.path("id").asString()).append(" ")
                .append(r.path("statement").asString()).append('\n'));
        readiness.put("releaseNotes", notes.toString());
        long passed = checks.valueStream().filter(c -> c.path("passed").asBoolean()).count();
        return new AgentResult().artifact("releaseReadiness", readiness)
                .summary(passed + "/" + checks.size() + " readiness checks passed for " + newVersion);
    }

    /** Rolling back means redeploying the previous image; a first release has none, so it is simply not deployed. */
    static String rollbackPlan(boolean firstRelease, boolean newMigration, String oldVersion) {
        if (firstRelease) {
            return "First release: there is no earlier version to return to. Roll back by stopping the service; "
                    + "its database can be dropped, as nothing else depends on it.";
        }
        String redeploy = "redeploy the previous image (shortener-service:" + oldVersion + ") or revert the merge commit, "
                + "which makes the deploy workflow ship " + oldVersion + " again";
        return newMigration
                ? "Schema migrations are additive (new nullable columns), so " + oldVersion + " runs against the new "
                + "schema: " + redeploy + "; no down-migration needed."
                : "Stateless change: " + redeploy + ".";
    }

    /**
     * A person approved the code change that brings the schema change: on the implementation stage, or, when
     * the work was split by a plan, on the task stage that wrote the migration (its high-impact checkpoint).
     */
    static boolean migrationApproved(AgentContext ctx) {
        return ctx.context().all().keySet().stream()
                .filter(k -> k.equals("approval.implement") || k.startsWith("approval.task-"))
                .anyMatch(k -> ctx.artifact(k).map(a -> a.path("decision").asString().equals("APPROVE")).orElse(false));
    }

    private static void check(ArrayNode checks, String name, boolean passed, String detail) {
        checks.add(Json.object().put("name", name).put("passed", passed).put("detail", detail));
    }
}
