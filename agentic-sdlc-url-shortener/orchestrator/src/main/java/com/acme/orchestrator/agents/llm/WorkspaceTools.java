package com.acme.orchestrator.agents.llm;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.model.Finding;
import com.acme.orchestrator.governance.PolicyEngine;
import com.acme.orchestrator.support.Json;
import com.acme.orchestrator.support.MavenRunner;
import com.acme.orchestrator.support.SurefireReports;
import tools.jackson.databind.JsonNode;

/**
 * The tools a coding agent works with, on a private copy of the stage's workspace snapshot.
 *
 * <p>Controlled autonomy: the agent reads, searches, writes and runs the build freely inside its copy, but
 * every write and delete is checked by {@link PolicyEngine} first (write scope, released migrations,
 * secrets, personal data), and a blocked change is never written. Nothing reaches the run's workspace
 * directly: when the loop ends, the difference between the copy and the snapshot becomes a ChangeSet that
 * the coordinator checks again, applies, and puts through the gates.
 */
final class WorkspaceTools implements AutoCloseable {

    static final int MAX_READ_CHARS = 120_000;
    static final int MAX_LIST = 400;
    static final int MAX_HITS = 100;

    private final Path dir;
    private final Map<String, String> base;
    private final String agent;
    private final List<String> scope;
    private final PolicyEngine policy;
    private final MavenRunner maven;
    private final List<String> approvalNotes = new ArrayList<>();
    private String summary;
    private JsonNode traceability;
    private int testRuns;

    WorkspaceTools(AgentContext ctx, String agent, PolicyEngine policy, MavenRunner maven) {
        this.dir = ctx.scratchDir().resolve("agent-workspace");
        this.base = ctx.files();
        this.agent = agent;
        this.scope = ctx.scenario().autonomyOrDefault().scopeFor(agent);
        this.policy = policy;
        this.maven = maven;
        Workspace.deleteTree(dir);
        Workspace.writeTree(base, dir);
    }

    /** @param requireTraceability whether {@code finish} must map every requirement to tests */
    List<LlmGateway.Tool> tools(boolean requireTraceability) {
        List<LlmGateway.Tool> tools = new ArrayList<>();
        tools.add(new LlmGateway.Tool("list_files", "List the project's files (build output excluded), with sizes.",
                Map.of("prefix", "Only paths starting with this, e.g. src/main/java/ (optional)"), List.of(),
                a -> listFiles(a.getOrDefault("prefix", ""))));
        tools.add(new LlmGateway.Tool("read_file", "Read one file of the project.",
                Map.of("path", "Path relative to the project root"), List.of("path"), a -> readFile(a.get("path"))));
        tools.add(new LlmGateway.Tool("search", "Search file contents with a Java regular expression; returns path:line: text.",
                Map.of("pattern", "Java regular expression", "prefix", "Only paths starting with this (optional)"),
                List.of("pattern"), a -> search(a.get("pattern"), a.getOrDefault("prefix", ""))));
        tools.add(new LlmGateway.Tool("write_file",
                "Create or replace a file with its complete content. Checked by the change-control, security and "
                        + "privacy policy first; a rejected write is not applied and the reason is returned.",
                Map.of("path", "Path relative to the project root", "content", "The complete new content of the file"),
                List.of("path", "content"), a -> writeFile(a.get("path"), a.get("content"))));
        tools.add(new LlmGateway.Tool("delete_file", "Delete a file (checked by policy like a write).",
                Map.of("path", "Path relative to the project root"), List.of("path"), a -> deleteFile(a.get("path"))));
        tools.add(new LlmGateway.Tool("run_tests",
                "Compile and run the tests with Maven (real PostgreSQL and Redis through Testcontainers when the "
                        + "tests use them). Returns compile errors, or the failing tests with their messages.",
                Map.of("test", "Optional Surefire filter, e.g. LinkApiIT or LinkServiceTest#createsCode; omit to run everything"),
                List.of(), a -> runTests(a.get("test"))));
        tools.add(new LlmGateway.Tool("finish",
                "Call once when the work is complete and the tests pass. Then end your turn."
                        + (requireTraceability ? " traceability is required and must cover every requirement of the spec." : ""),
                Map.of("summary", "What you changed and why, for the reviewer",
                        "traceability", "JSON object: requirement id -> array of tests proving it as "
                                + "\"SimpleClassName#methodName\" ('Outer$Nested#method' for nested classes), or "
                                + "\"SimpleClassName\" when the whole class proves it (every test in it must pass)"),
                requireTraceability ? List.of("summary", "traceability") : List.of("summary"),
                a -> finish(a.get("summary"), a.get("traceability"), requireTraceability)));
        return tools;
    }

    // ---- tools ----------------------------------------------------------------------------

    String listFiles(String prefix) {
        List<String> lines = new ArrayList<>();
        current().forEach((path, content) -> {
            if (path.startsWith(prefix == null ? "" : prefix)) {
                lines.add(path + "  (" + content.length() + " chars)");
            }
        });
        if (lines.isEmpty()) {
            return "(no files" + (prefix == null || prefix.isBlank() ? ": the project is empty)" : " under " + prefix + ")");
        }
        return lines.size() > MAX_LIST ? String.join("\n", lines.subList(0, MAX_LIST)) + "\n... "
                + (lines.size() - MAX_LIST) + " more; narrow the prefix" : String.join("\n", lines);
    }

    String readFile(String raw) {
        String path = normalise(raw);
        Path f = dir.resolve(path);
        if (!Files.isRegularFile(f)) {
            return "ERROR: no such file: " + path;
        }
        String content = read(f);
        return content.length() > MAX_READ_CHARS ? content.substring(0, MAX_READ_CHARS) + "\n... (truncated)" : content;
    }

    String search(String regex, String prefix) {
        Pattern p;
        try {
            p = Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            return "ERROR: invalid regular expression: " + e.getDescription();
        }
        List<String> hits = new ArrayList<>();
        for (var e : current().entrySet()) {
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

    String writeFile(String raw, String content) {
        String path = normalise(raw);
        String after = content == null ? "" : content.replace("\r\n", "\n");
        if (!after.endsWith("\n")) {
            after += "\n";
        }
        String rejected = checkPolicy(new ChangeSet.FileChange(path, base.get(path), after));
        if (rejected != null) {
            return rejected;
        }
        try {
            Path f = dir.resolve(path);
            Files.createDirectories(f.getParent());
            Files.writeString(f, after, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return "Written: " + path + approvalSuffix(path);
    }

    String deleteFile(String raw) {
        String path = normalise(raw);
        Path f = dir.resolve(path);
        if (!Files.isRegularFile(f)) {
            return "ERROR: no such file: " + path;
        }
        if (base.containsKey(path)) {
            String rejected = checkPolicy(new ChangeSet.FileChange(path, base.get(path), null));
            if (rejected != null) {
                return rejected;
            }
        }
        try {
            Files.delete(f);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return "Deleted: " + path + approvalSuffix(path);
    }

    String runTests(String filter) {
        testRuns++;
        Workspace.deleteTree(dir.resolve("target/surefire-reports"));
        List<String> goals = new ArrayList<>(List.of("test"));
        if (filter != null && !filter.isBlank()) {
            goals.add("-Dtest=" + filter.strip());
            goals.add("-Dsurefire.failIfNoSpecifiedTests=false");
        }
        try {
            MavenRunner.Result r = maven.run(dir, 900, goals.toArray(String[]::new));
            SurefireReports.Summary s = SurefireReports.read(dir);
            if (s.total() == 0) {
                return r.ok() ? "BUILD OK, but no tests ran" + (filter == null ? "" : " for filter " + filter)
                        : "BUILD FAILED before tests ran:\n" + errorLines(r.outputTail());
            }
            StringBuilder sb = new StringBuilder("Tests: " + s.total() + " run, " + s.passed() + " passed, "
                    + (s.failures() + s.errors()) + " failed, " + s.skipped() + " skipped");
            if (!s.failed().isEmpty()) {
                sb.append("\nFailing:");
                s.failed().stream().limit(40).forEach(f -> sb.append("\n- ").append(f));
                if (!r.ok()) {
                    sb.append("\nBuild output:\n").append(errorLines(r.outputTail()));
                }
            }
            return sb.toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERROR: interrupted";
        } catch (Exception e) {
            return "ERROR: could not run the build: " + e.getMessage();
        }
    }

    String finish(String summary, String traceabilityJson, boolean required) {
        JsonNode trace = null;
        if (traceabilityJson != null && !traceabilityJson.isBlank()) {
            try {
                trace = Json.MAPPER.readTree(traceabilityJson);
            } catch (RuntimeException e) {
                return "ERROR: traceability is not valid JSON: " + e.getMessage() + ". Call finish again.";
            }
            if (!trace.isObject()) {
                return "ERROR: traceability must be a JSON object of requirement id -> array of tests. Call finish again.";
            }
        } else if (required) {
            return "ERROR: traceability is required. Call finish again with it.";
        }
        this.summary = summary == null ? "" : summary.strip();
        this.traceability = trace;
        return "Recorded. End your turn now, without further tool calls.";
    }

    // ---- results ----------------------------------------------------------------------------

    boolean finished() {
        return summary != null;
    }

    String summary() {
        return summary;
    }

    JsonNode traceability() {
        return traceability == null ? Json.object() : traceability;
    }

    int testRuns() {
        return testRuns;
    }

    List<String> approvalNotes() {
        return approvalNotes;
    }

    /** The agent's work as a ChangeSet against the snapshot the stage started from. */
    ChangeSet changes() {
        Map<String, String> after = current();
        List<ChangeSet.FileChange> changes = new ArrayList<>();
        TreeSet<String> paths = new TreeSet<>(base.keySet());
        paths.addAll(after.keySet());
        for (String p : paths) {
            if (!Objects.equals(base.get(p), after.get(p))) {
                changes.add(new ChangeSet.FileChange(p, base.get(p), after.get(p)));
            }
        }
        return new ChangeSet(changes);
    }

    @Override
    public void close() {
        try {
            Workspace.deleteTree(dir);
        } catch (UncheckedIOException e) {
            // a build may still hold a file handle on Windows; scratch space is disposable
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    private Map<String, String> current() {
        return Workspace.tree(dir);
    }

    /** BLOCK and CRITICAL findings reject the change; APPROVAL findings are noted for the reviewer. */
    private String checkPolicy(ChangeSet.FileChange change) {
        List<Finding> findings = policy.evaluate(agent, new ChangeSet(List.of(change)), scope, Integer.MAX_VALUE);
        List<Finding> blocking = findings.stream()
                .filter(f -> f.severity() == Finding.Severity.BLOCK || f.severity() == Finding.Severity.CRITICAL).toList();
        if (!blocking.isEmpty()) {
            StringBuilder sb = new StringBuilder("REJECTED by policy, nothing was written:");
            blocking.forEach(f -> sb.append("\n- ").append(f));
            return sb.toString();
        }
        findings.stream().filter(f -> f.severity() == Finding.Severity.APPROVAL)
                .forEach(f -> approvalNotes.add(f.toString()));
        return null;
    }

    private String approvalSuffix(String path) {
        List<String> notes = approvalNotes.stream().filter(n -> n.contains(path)).toList();
        return notes.isEmpty() ? "" : "\nNote: a human must approve this before release: " + String.join("; ", notes);
    }

    private static String normalise(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("empty path");
        }
        String p = raw.strip().replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        if (p.startsWith("/") || p.contains(":") || List.of(p.split("/")).contains("..")) {
            throw new IllegalArgumentException("unsafe path: " + raw);
        }
        return p;
    }

    private static String read(Path f) {
        try {
            return Files.readString(f, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The lines of a Maven log that explain a failure, not the whole tail. */
    static String errorLines(String tail) {
        List<String> errors = tail.lines().filter(l -> l.contains("[ERROR]") || l.contains("error:"))
                .filter(l -> !l.contains("-> [Help") && !l.contains("Re-run Maven") && !l.contains("full stack trace")
                        && !l.contains("For more information") && !l.contains("cwiki.apache.org"))
                .limit(60).toList();
        return errors.isEmpty() ? tail : String.join("\n", errors);
    }

    /** For tests: the copy the agent works in. */
    Path dir() {
        return dir;
    }
}
