package com.acme.orchestrator.release;

import com.acme.orchestrator.engine.ContextStore;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.support.Json;
import tools.jackson.databind.JsonNode;

/**
 * The commit message and pull request description of an agent-built release: what a reviewer needs to decide
 * on the PR without opening the console (requirements, decisions, readiness evidence, rollback), and where the
 * full record is (run id, audit log).
 */
public record ReleaseNotes(String title, String version, String commitMessage, String pullRequestBody) {

    static final int MAX_LIST = 25;

    public static ReleaseNotes of(RunState state, ContextStore context, String path) {
        JsonNode spec = context.value("spec").orElse(Json.object());
        JsonNode design = context.value("design").orElse(Json.object());
        JsonNode readiness = context.value("releaseReadiness").orElse(Json.object());
        JsonNode tests = context.value("testReport").orElse(Json.object());
        JsonNode security = context.value("securityReport").orElse(Json.object());
        String version = readiness.path("version").asString("");
        String what = oneLine(spec.path("title").asString(state.runId));
        String title = (path.isEmpty() ? "" : path + " ") + (version.isEmpty() ? "" : version + ": ") + what;
        if (title.length() > 120) {
            title = title.substring(0, 117) + "...";
        }

        StringBuilder msg = new StringBuilder(title).append("\n\n");
        list(msg, spec.path("requirements"), r -> r.path("id").asString() + " " + oneLine(r.path("statement").asString()));
        msg.append("\nBuilt by the agentic SDLC orchestrator, run ").append(state.runId).append(".\n");
        msg.append("Every stage, decision and approval is in runs/").append(state.runId).append("/audit.jsonl.\n");

        StringBuilder pr = new StringBuilder();
        pr.append("> Built by the agentic SDLC orchestrator, run `").append(state.runId).append("`. ")
                .append("Requirements, design and plan were approved by a person; this PR is the release checkpoint. ")
                .append("**Merging it releases ").append(version.isEmpty() ? "the change" : version)
                .append("**; closing it ends the run without a release.\n\n");
        pr.append("## What changes\n\n").append(oneLine(spec.path("source").asString(what))).append("\n\n");
        pr.append("### Requirements\n\n");
        list(pr, spec.path("requirements"), r -> "**" + r.path("id").asString() + "** "
                + oneLine(r.path("statement").asString()));
        if (spec.path("surfaces").size() > 0) {
            pr.append("\n### Who uses it\n\n");
            list(pr, spec.path("surfaces"), s -> s.path("kind").asString() + " for " + s.path("audience").asString()
                    + ": " + s.path("scope").asString() + " (" + oneLine(s.path("basis").asString()) + ")");
        }
        if (design.path("decisions").size() > 0) {
            pr.append("\n### Design decisions\n\n");
            list(pr, design.path("decisions"), d -> "**" + oneLine(d.path("topic").asString()) + ":** "
                    + oneLine(d.path("choice").asString()));
        }
        pr.append("\n## Evidence\n\n| Check | Result | Detail |\n|---|---|---|\n");
        readiness.path("checks").forEach(c -> pr.append("| ").append(c.path("name").asString()).append(" | ")
                .append(c.path("passed").asBoolean() ? "pass" : "**FAIL**").append(" | ")
                .append(cell(c.path("detail").asString())).append(" |\n"));
        pr.append("\nTests in the sandbox: ").append(tests.path("passed").asInt()).append('/')
                .append(tests.path("total").asInt()).append(" passed. Security review: ")
                .append(security.path("blocking").asInt()).append(" blocking finding(s). ")
                .append("CI on this PR re-runs the full suite independently.\n");
        JsonNode diff = readiness.path("diff");
        if (!diff.isMissingNode()) {
            pr.append("\nDiff: ").append(diff.path("filesChanged").asInt()).append(" file(s), +")
                    .append(diff.path("linesAdded").asInt()).append(" / -").append(diff.path("linesRemoved").asInt())
                    .append(" lines.\n");
        }
        if (readiness.path("risks").size() > 0) {
            pr.append("\n## Risks\n\n");
            list(pr, readiness.path("risks"), r -> oneLine(r.path("risk").asString()) + " (likelihood "
                    + r.path("likelihood").asString() + ", impact " + r.path("impact").asString() + "): "
                    + oneLine(r.path("mitigation").asString()));
        }
        pr.append("\n## Rollback\n\n").append(oneLine(readiness.path("rollbackPlan").asString("Revert this PR.")))
                .append("\n\n## Review\n\n")
                .append("- [ ] CI is green\n- [ ] The change matches the approved requirements\n")
                .append("- [ ] Rollback plan is acceptable\n");
        return new ReleaseNotes(title, version, msg.toString(), pr.toString());
    }

    private static void list(StringBuilder sb, JsonNode items, java.util.function.Function<JsonNode, String> line) {
        int n = 0;
        for (JsonNode item : items) {
            if (n++ == MAX_LIST) {
                sb.append("- ... and ").append(items.size() - MAX_LIST).append(" more (see the run report)\n");
                break;
            }
            sb.append("- ").append(line.apply(item)).append('\n');
        }
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").strip();
    }

    private static String cell(String s) {
        return oneLine(s).replace("|", "\\|");
    }
}
