package com.acme.orchestrator.governance;

import java.io.Console;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.acme.orchestrator.model.ApprovalDecision;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.model.ScenarioSpec;
import com.acme.orchestrator.support.Json;
import tools.jackson.databind.JsonNode;

/**
 * Human checkpoints. A request is always written to
 * {@code runs/<id>/approvals/<stage>.request.json} so the reviewer sees
 * exactly what they are approving. Decisions come from, in order:
 * <ol>
 *   <li>scripted decisions in the scenario (reproducible demos and CI),</li>
 *   <li>an interactive console prompt (mode {@code interactive}),</li>
 *   <li>the approval inbox, filled by {@code approve} on the CLI or {@code POST /runs/{id}/approvals/{stage}}.</li>
 * </ol>
 * When none has a decision the run pauses durably and can be resumed later.
 */
public final class ApprovalGateway {

    public enum Mode { SCRIPTED, INTERACTIVE, INBOX }

    private final Mode mode;
    private final ScenarioSpec scenario;
    private final Path approvalsDir;

    public ApprovalGateway(Mode mode, ScenarioSpec scenario, Path runDir) {
        this.mode = mode;
        this.scenario = scenario;
        this.approvalsDir = runDir.resolve("approvals");
    }

    public record Request(String runId, String stage, String summary, List<String> reasons, JsonNode details) {
    }

    public Optional<ApprovalDecision> request(Request request, RunState state) {
        writeRequest(request);
        if (mode == Mode.SCRIPTED) {
            Optional<ApprovalDecision> scripted = nextScripted(request.stage(), state);
            if (scripted.isPresent()) {
                return scripted;
            }
        }
        if (mode == Mode.INTERACTIVE) {
            Optional<ApprovalDecision> console = askConsole(request);
            if (console.isPresent()) {
                return console;
            }
        }
        return takeFromInbox(request.stage());
    }

    private Optional<ApprovalDecision> nextScripted(String stage, RunState state) {
        if (scenario.approvals() == null || scenario.approvals().decisions() == null) {
            return Optional.empty();
        }
        List<ApprovalDecision> list = scenario.approvals().decisions().getOrDefault(stage, List.of());
        int cursor = state.approvalCursor.getOrDefault(stage, 0);
        if (cursor >= list.size()) {
            ApprovalDecision standing = scenario.approvals().standing() == null ? null
                    : scenario.approvals().standing().get(stage);
            if (standing == null) {
                return Optional.empty();
            }
            // Attributed to the owner who granted it, and marked as standing in the audit trail.
            return Optional.of(new ApprovalDecision(standing.decision(), standing.approver(),
                    "[standing approval] " + standing.comment(), standing.amendment(), standing.reopen(),
                    standing.answers()));
        }
        state.approvalCursor.put(stage, cursor + 1);
        return Optional.of(list.get(cursor));
    }

    private Optional<ApprovalDecision> askConsole(Request request) {
        Console console = System.console();
        if (console == null) {
            return Optional.empty();
        }
        console.printf("%n=== APPROVAL REQUIRED: %s ===%nWhy: %s%n%n%s%nFull detail: %s%n%n", request.stage(),
                String.join("; ", request.reasons()), render(request.details()),
                approvalsDir.resolve(request.stage() + ".request.json"));
        String answer = console.readLine("Decision [approve / reject / amend / skip = decide later]: ").strip().toLowerCase();
        if (answer.isEmpty() || answer.startsWith("s")) {
            return Optional.empty();
        }
        String who = "";
        while (who.isBlank()) {
            who = console.readLine("Your name (recorded in the audit trail): ").strip();
        }
        ApprovalDecision.Kind kind = answer.startsWith("am") ? ApprovalDecision.Kind.AMEND
                : answer.startsWith("a") ? ApprovalDecision.Kind.APPROVE : ApprovalDecision.Kind.REJECT;
        String comment = console.readLine(kind == ApprovalDecision.Kind.REJECT
                ? "What must change (the agent gets this as feedback): " : "Comment: ").strip();
        String amendment = null;
        String reopen = null;
        if (kind == ApprovalDecision.Kind.AMEND) {
            amendment = console.readLine("Amendment (a requirement that must hold): ").strip();
            String r = console.readLine("Earlier stage to reopen with it [blank = %s]: ", request.stage()).strip();
            reopen = r.isEmpty() ? null : r;
        }
        Map<String, String> answers = new LinkedHashMap<>();
        JsonNode questions = openQuestions(request.details());
        if (questions != null && kind == ApprovalDecision.Kind.APPROVE) {
            for (JsonNode q : questions) {
                answers.put(q.path("id").asString(), console.readLine("Answer to %s, option id or your own words [blank = %s]: ",
                        q.path("id").asString(), q.path("recommended").asString("recommended")).strip());
            }
        }
        return Optional.of(new ApprovalDecision(kind, who, comment, amendment, reopen, answers));
    }

    private static JsonNode openQuestions(JsonNode details) {
        if (details == null) {
            return null;
        }
        // The clarifier's request is the complete list: the analyst's questions plus any it added itself.
        JsonNode prepared = details.path("clarificationRequest").path("openQuestions");
        if (prepared.isArray() && !prepared.isEmpty()) {
            return prepared;
        }
        for (JsonNode artifact : details) {
            if (artifact.path("openQuestions").isArray() && !artifact.path("openQuestions").isEmpty()) {
                return artifact.path("openQuestions");
            }
        }
        return null;
    }

    /** A readable summary of what is up for review (console and web console); the request file has everything. */
    public static String render(JsonNode details) {
        if (details == null || details.isEmpty()) {
            return "(no artifacts)";
        }
        StringBuilder sb = new StringBuilder();
        details.properties().forEach(e -> {
            String key = e.getKey();
            JsonNode v = e.getValue();
            if (v.path("openQuestions").isArray() && !v.path("openQuestions").isEmpty()) {
                sb.append("Open questions:\n");
                v.path("openQuestions").forEach(q -> {
                    sb.append("  ").append(q.path("id").asString()).append(": ").append(q.path("question").asString()).append('\n');
                    q.path("options").forEach(o -> sb.append("      ").append(o.path("id").asString()).append(") ")
                            .append(o.path("label").asString()).append(" - ").append(o.path("impact").asString()).append('\n'));
                    sb.append("      recommended: ").append(q.path("recommended").asString()).append('\n');
                });
            }
            switch (key) {
                case "spec" -> {
                    sb.append("Requirements (").append(v.path("requirements").size()).append("):\n");
                    v.path("requirements").forEach(r -> sb.append("  ").append(r.path("id").asString()).append(" [")
                            .append(r.path("priority").asString()).append("] ").append(line(r.path("statement").asString()))
                            .append('\n'));
                    if (!v.path("nonFunctional").isEmpty()) {
                        sb.append("Non-functional:\n");
                        v.path("nonFunctional").forEach(n -> sb.append("  ").append(n.path("id").asString()).append(' ')
                                .append(line(n.path("statement").asString())).append(" -> ").append(n.path("target").asString()).append('\n'));
                    }
                    v.path("assumptions").forEach(a -> sb.append("  assumption: ").append(line(a.asString())).append('\n'));
                    if (!v.path("surfaces").isEmpty()) {
                        sb.append("User-facing surfaces:\n");
                        v.path("surfaces").forEach(s -> sb.append("  ").append(s.path("kind").asString()).append(" for ")
                                .append(s.path("audience").asString()).append(": ").append(s.path("scope").asString())
                                .append(" (").append(line(s.path("basis").asString())).append(")\n"));
                    }
                }
                case "design" -> {
                    sb.append("Components:\n");
                    v.path("components").forEach(c -> sb.append("  ").append(c.path("name").asString()).append(' ')
                            .append(c.path("realizes")).append('\n'));
                    sb.append("Decisions:\n");
                    v.path("decisions").forEach(d -> sb.append("  ").append(d.path("topic").asString()).append(": ")
                            .append(line(d.path("choice").asString())).append('\n'));
                    sb.append("Risks: ").append(v.path("risks").size()).append(", API lines: ")
                            .append(v.path("apiContract").size()).append('\n');
                }
                case "plan" -> {
                    sb.append("Plan: ").append(line(v.path("summary").asString())).append('\n');
                    v.path("tasks").forEach(t -> sb.append("  ").append(t.path("id").asString()).append(' ')
                            .append(t.path("title").asString()).append("  after ").append(t.path("dependsOn"))
                            .append("  delivers ").append(t.path("requirements")).append('\n'));
                }
                case "releaseReadiness" -> {
                    sb.append("Release ").append(v.path("version").asString()).append(" readiness:\n");
                    v.path("checks").forEach(c -> sb.append("  ").append(c.path("passed").asBoolean() ? "PASS " : "FAIL ")
                            .append(c.path("name").asString()).append(": ").append(c.path("detail").asString()).append('\n'));
                    sb.append("Rollback: ").append(line(v.path("rollbackPlan").asString())).append('\n');
                }
                case "diff" -> sb.append("Change: ").append(v.path("filesChanged").asInt()).append(" file(s), +")
                        .append(v.path("linesAdded").asInt()).append(" -").append(v.path("linesRemoved").asInt())
                        .append(" lines\n");
                default -> {
                    if (v.has("note")) {
                        sb.append(key).append(": ").append(line(v.path("note").asString())).append('\n');
                    }
                    if (v.path("needsApproval").isArray() && !v.path("needsApproval").isEmpty()) {
                        v.path("needsApproval").forEach(n -> sb.append("  needs approval: ").append(n.asString()).append('\n'));
                    }
                }
            }
        });
        return sb.toString();
    }

    private static String line(String s) {
        String one = s == null ? "" : s.replace('\n', ' ').strip();
        return one.length() > 160 ? one.substring(0, 157) + "..." : one;
    }

    /** Called by the CLI / REST API to record a decision for a paused run. */
    public static Path submit(Path runDir, String stage, ApprovalDecision decision) {
        try {
            Path dir = runDir.resolve("approvals");
            Files.createDirectories(dir);
            Path file = dir.resolve(stage + ".decision.json");
            Json.MAPPER.writeValue(file.toFile(), decision);
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Optional<ApprovalDecision> takeFromInbox(String stage) {
        Path file = approvalsDir.resolve(stage + ".decision.json");
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            ApprovalDecision decision = Json.MAPPER.readValue(file.toFile(), ApprovalDecision.class);
            Path processed = approvalsDir.resolve("processed");
            Files.createDirectories(processed);
            Files.move(file, processed.resolve(stage + "." + System.currentTimeMillis() + ".json"),
                    StandardCopyOption.REPLACE_EXISTING);
            return Optional.of(decision);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void writeRequest(Request request) {
        try {
            Files.createDirectories(approvalsDir);
            Json.MAPPER.writeValue(approvalsDir.resolve(request.stage() + ".request.json").toFile(), request);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
