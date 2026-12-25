package com.acme.orchestrator.agents.llm;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import tools.jackson.databind.JsonNode;

/**
 * Answers a person's questions about a run, at any point: while it works ("what is the implementer doing?"),
 * at a checkpoint before they decide ("can REQ-5 be proven by a test?", "what happens if I reject?"), after it
 * stops or ends ("why did verify fail?"). The model sees where the run stands, any checkpoint waiting for a
 * decision, the latest events and the conversation so far, and can read the run's artifacts, its full event
 * history and its staging workspace through read-only tools. It changes nothing and decides nothing.
 */
public final class RunAdvisor {

    static final int MAX_TURNS = 12;
    static final int MAX_CHECKPOINT_CHARS = 60_000;
    static final int MAX_WORKFLOW_CHARS = 20_000;
    static final int MAX_READ_CHARS = 60_000;
    static final int MAX_HITS = 80;
    static final int RECENT_EVENTS = 25;
    static final int EARLIER_EXCHANGES = 10;

    static final String SYSTEM = """
            You answer a person's questions about a run of an automated software delivery system: agents turn a \
            request into a spec, design, plan, code, tests and a release, and people approve the work at \
            checkpoints. The run may be working, paused at a checkpoint, stopped or finished. You can read the \
            run's artifacts (spec, design, plan, test and security reports...), its full event history and its \
            staging workspace (the code as it stands now), read-only. You cannot change anything, and you do not \
            decide: decisions are the person's.

            How a run works, so you can explain what happened and what a choice leads to:
            - At a checkpoint: Approve accepts the stage's output and the run continues. Reject redoes the stage, \
            with the reviewer's comment as the agent's brief. Amend adds a requirement and re-runs from a stage \
            the reviewer picks (usually "requirements" for a new or changed requirement); every stage after it \
            is redone.
            - After implementation, the verify stage runs every test and requires each requirement of the spec to \
            be traced to tests that ran and passed (a test method, or a whole test class). A requirement no test \
            can prove stops the run there after its recovery cycles.
            - Tests may not read docs/ (policy TST-001). The docs stage writes docs/CHANGELOG.md and docs/API.md \
            automatically: the changelog entry is the spec's title followed by each requirement's statement.
            - Each agent may write only the paths its writeScopes allow in the workflow shown in the brief.
            - A stopped run can be resumed; a failing gate reopens the stage it names with the findings.

            How to answer:
            - Lead with the answer, in plain language and briefly. Then the evidence: requirement ids, stage and \
            artifact names, file paths with line numbers, event times, numbers from reports.
            - Use the tools to check before you claim something about the code, an artifact or the history. If \
            you could not see or check something, say so; never guess. Keep what the run shows apart from your \
            own inference. The run may move on while you answer: say "at the time of reading" where it matters.
            - If asked what to do, set out the options and what each leads to, with your recommendation if you \
            have one; the person decides.
            - Markdown is fine: short paragraphs, lists, `code`. No headings.
            """;

    /** One earlier question in the conversation and its answer. */
    public record Exchange(String question, String answer) {
    }

    /**
     * What the advisor knows about the run when a question is asked.
     *
     * @param request     what the run was asked to do, in the requester's words
     * @param status      the run's status and why, e.g. "PAUSED_FOR_APPROVAL: awaiting human decision on [plan]"
     * @param stages      one line per stage: id, status, how many times it ran
     * @param checkpoints the checkpoints waiting for a decision, as the console shows them
     * @param events      the run's audit events as one line each, oldest first
     * @param artifacts   the latest version of each artifact, by name
     * @param files       the staging workspace: path to content
     * @param workflow    the run's workflow (scenario.yaml): stages, gates, write scopes
     * @param earlier     the conversation so far, oldest first
     */
    public record RunView(String request, String status, List<String> stages, List<JsonNode> checkpoints,
                          List<String> events, Map<String, JsonNode> artifacts, Map<String, String> files,
                          String workflow, List<Exchange> earlier) {
    }

    public record Answer(String text, String model, long inputTokens, long outputTokens, int turns) {
    }

    private RunAdvisor() {
    }

    public static Answer answer(LlmGateway llm, RunView v, String question) {
        LlmGateway.ToolLoop loop = llm.runTools(SYSTEM, brief(v, question), tools(v), MAX_TURNS);
        String text = loop.finalText() == null ? "" : loop.finalText().strip();
        return new Answer(text.isEmpty() ? "(the model gave no answer)" : text, loop.model(), loop.inputTokens(),
                loop.outputTokens(), loop.turns());
    }

    static String brief(RunView v, String question) {
        StringBuilder b = new StringBuilder();
        b.append("# What the run was asked to do\n").append(v.request() == null ? "" : v.request()).append("\n\n");
        b.append("# Where it stands\n").append(v.status()).append('\n');
        v.stages().forEach(s -> b.append("- ").append(s).append('\n'));
        b.append('\n');
        if (v.checkpoints().isEmpty()) {
            b.append("# Checkpoints waiting for a decision\nNone at the time of reading.\n\n");
        } else {
            for (JsonNode cp : v.checkpoints()) {
                b.append("# Checkpoint waiting for a decision: ").append(cp.path("stage").asString()).append('\n');
                b.append("Why the run stopped here: ").append(cp.path("reasons").toString()).append('\n');
                b.append("What is up for review (JSON):\n")
                        .append(cut(cp.path("details").toPrettyString(), MAX_CHECKPOINT_CHARS)).append("\n\n");
            }
        }
        List<String> recent = v.events().subList(Math.max(0, v.events().size() - RECENT_EVENTS), v.events().size());
        b.append("# Latest events (").append(recent.size()).append(" of ").append(v.events().size())
                .append("; read_events finds the rest)\n");
        recent.forEach(e -> b.append(e).append('\n'));
        b.append('\n');
        b.append("# The run's workflow (scenario.yaml)\n").append(cut(v.workflow() == null ? "" : v.workflow(), MAX_WORKFLOW_CHARS))
                .append("\n\n");
        b.append("# Artifacts you can read with read_artifact\n").append(String.join(", ", v.artifacts().keySet())).append("\n\n");
        List<Exchange> earlier = v.earlier().subList(Math.max(0, v.earlier().size() - EARLIER_EXCHANGES), v.earlier().size());
        if (!earlier.isEmpty()) {
            b.append("# The conversation so far\n");
            earlier.forEach(e -> b.append("Q: ").append(e.question()).append("\nA: ").append(e.answer()).append("\n\n"));
        }
        b.append("# The question\n").append(question).append('\n');
        return b.toString();
    }

    static List<LlmGateway.Tool> tools(RunView v) {
        List<LlmGateway.Tool> tools = new ArrayList<>();
        tools.add(new LlmGateway.Tool("read_artifact", "Read one of the run's artifacts (latest version) as JSON.",
                Map.of("name", "Artifact name, e.g. spec, design, plan, testReport"), List.of("name"),
                a -> readArtifact(v, a.get("name"))));
        tools.add(new LlmGateway.Tool("read_events",
                "Read the run's event history (audit log), one event per line, oldest first: stage starts and ends, "
                        + "gate results, decisions, retries, rollbacks, model changes.",
                Map.of("contains", "Only events whose line contains this text, case ignored (optional)",
                        "last", "How many of the matching events to return, newest last (optional, default 60)"),
                List.of(), a -> readEvents(v, a.get("contains"), a.get("last"))));
        tools.add(new LlmGateway.Tool("list_files", "List the staging workspace's files, with sizes.",
                Map.of("prefix", "Only paths starting with this, e.g. src/test/ (optional)"), List.of(),
                a -> listFiles(v, a.getOrDefault("prefix", ""))));
        tools.add(new LlmGateway.Tool("read_file", "Read one file of the staging workspace.",
                Map.of("path", "Path relative to the project root"), List.of("path"), a -> readFile(v, a.get("path"))));
        tools.add(new LlmGateway.Tool("search", "Search the staging workspace with a Java regular expression; returns path:line: text.",
                Map.of("pattern", "Java regular expression", "prefix", "Only paths starting with this (optional)"),
                List.of("pattern"), a -> search(v, a.get("pattern"), a.getOrDefault("prefix", ""))));
        return tools;
    }

    static String readArtifact(RunView v, String name) {
        JsonNode value = name == null ? null : v.artifacts().get(name.strip());
        return value == null ? "ERROR: no artifact '" + name + "'; there are: " + String.join(", ", v.artifacts().keySet())
                : cut(value.toPrettyString(), MAX_READ_CHARS);
    }

    static String readEvents(RunView v, String contains, String last) {
        String needle = contains == null ? "" : contains.strip().toLowerCase(Locale.ROOT);
        List<String> matching = v.events().stream().filter(e -> e.toLowerCase(Locale.ROOT).contains(needle)).toList();
        int n;
        try {
            n = last == null || last.isBlank() ? 60 : Math.max(1, Math.min(400, Integer.parseInt(last.strip())));
        } catch (NumberFormatException e) {
            n = 60;
        }
        List<String> out = matching.subList(Math.max(0, matching.size() - n), matching.size());
        return out.isEmpty() ? "(no matching events)" : (matching.size() > out.size()
                ? "(" + (matching.size() - out.size()) + " earlier matching events not shown)\n" : "") + String.join("\n", out);
    }

    static String listFiles(RunView v, String prefix) {
        List<String> lines = new ArrayList<>();
        v.files().forEach((path, content) -> {
            if (path.startsWith(prefix == null ? "" : prefix)) {
                lines.add(path + "  (" + content.length() + " chars)");
            }
        });
        return lines.isEmpty() ? "(no files)" : String.join("\n", lines.subList(0, Math.min(lines.size(), 400)))
                + (lines.size() > 400 ? "\n... " + (lines.size() - 400) + " more; narrow the prefix" : "");
    }

    static String readFile(RunView v, String path) {
        String p = path == null ? "" : path.strip().replace('\\', '/').replaceFirst("^\\./", "");
        String content = v.files().get(p);
        return content == null ? "ERROR: no such file: " + p : cut(content, MAX_READ_CHARS);
    }

    static String search(RunView v, String regex, String prefix) {
        Pattern p;
        try {
            p = Pattern.compile(regex == null ? "" : regex);
        } catch (PatternSyntaxException e) {
            return "ERROR: invalid regular expression: " + e.getDescription();
        }
        List<String> hits = new ArrayList<>();
        for (var e : v.files().entrySet()) {
            if (!e.getKey().startsWith(prefix == null ? "" : prefix)) {
                continue;
            }
            String[] lines = e.getValue().split("\n", -1);
            for (int i = 0; i < lines.length && hits.size() < MAX_HITS; i++) {
                if (p.matcher(lines[i]).find()) {
                    String line = lines[i].strip();
                    hits.add(e.getKey() + ":" + (i + 1) + ": " + (line.length() > 200 ? line.substring(0, 200) + "..." : line));
                }
            }
        }
        return hits.isEmpty() ? "(no matches)" : String.join("\n", hits)
                + (hits.size() == MAX_HITS ? "\n... (first " + MAX_HITS + " matches)" : "");
    }

    static String cut(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "\n... (cut: " + text.length() + " characters in all)";
    }
}
