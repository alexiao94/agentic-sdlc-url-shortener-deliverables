package com.acme.orchestrator.engine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.acme.orchestrator.support.MavenRunner;
import tools.jackson.databind.JsonNode;

/**
 * Entry/exit gates: named, deterministic predicates over the context and the
 * workspace. A gate either passes or returns the reason it failed, which
 * becomes feedback for the next attempt.
 *
 * <pre>
 * artifact:KEY           artifact KEY exists
 * spec_complete          every requirement has at least one acceptance criterion
 * no_open_questions      the spec has no unanswered clarification questions
 * surfaces_declared      the spec says how people reach the product, and every surface (API, web, ...)
 *                        is in or out of scope for a stated reason: who needs it, the request, or an answer
 * design_covers_spec     every requirement is realised by a design element
 * plan_valid             the plan's tasks have unique ids, known acyclic dependencies, and deliver every requirement
 * build_compiles         the workspace compiles (mvn compile in a scratch copy)
 * tests_passed           test report has tests and no failures or errors
 * acceptance_verified    every acceptance-traced requirement has passing tests
 * no_blocking_findings   security report has no BLOCK or CRITICAL findings
 * release_ready          every release-readiness check passed
 * </pre>
 */
public final class GateEvaluator {

    private final ContextStore context;
    private final Workspace workspace;
    private final MavenRunner maven;
    private final Path scratchRoot;

    public GateEvaluator(ContextStore context, Workspace workspace, MavenRunner maven, Path scratchRoot) {
        this.context = context;
        this.workspace = workspace;
        this.maven = maven;
        this.scratchRoot = scratchRoot;
    }

    /** @return failure reasons; empty when all gates pass */
    public List<String> evaluate(List<String> gates) throws Exception {
        List<String> failures = new ArrayList<>();
        for (String gate : gates) {
            String failure = check(gate);
            if (failure != null) {
                failures.add(gate + ": " + failure);
            }
        }
        return failures;
    }

    private String check(String gate) throws Exception {
        if (gate.startsWith("artifact:")) {
            String key = gate.substring("artifact:".length());
            return context.latest(key).isPresent() ? null : "artifact '" + key + "' missing";
        }
        return switch (gate) {
            case "spec_complete" -> specComplete();
            case "no_open_questions" -> noOpenQuestions();
            case "surfaces_declared" -> surfacesDeclared(need("spec"));
            case "design_covers_spec" -> designCoversSpec();
            case "plan_valid" -> planValid(need("plan"), need("spec"));
            case "build_compiles" -> buildCompiles();
            case "tests_passed" -> testsPassed();
            case "acceptance_verified" -> acceptanceVerified();
            case "no_blocking_findings" -> noBlockingFindings();
            case "release_ready" -> releaseReady();
            default -> "unknown gate";
        };
    }

    private JsonNode need(String key) {
        return context.value(key).orElseThrow(() -> new IllegalStateException("artifact '" + key + "' missing"));
    }

    private String specComplete() {
        JsonNode reqs = need("spec").path("requirements");
        if (!reqs.isArray() || reqs.isEmpty()) {
            return "spec has no requirements";
        }
        List<String> missing = new ArrayList<>();
        for (JsonNode r : reqs) {
            if (!r.path("acceptance").isArray() || r.path("acceptance").isEmpty()) {
                missing.add(r.path("id").asString());
            }
        }
        return missing.isEmpty() ? null : "requirements without acceptance criteria: " + missing;
    }

    private String noOpenQuestions() {
        JsonNode q = need("spec").path("openQuestions");
        return q.isArray() && !q.isEmpty() ? q.size() + " open clarification question(s)" : null;
    }

    /**
     * Who uses the product, and through what, decides what gets built: each surface is built only when its
     * users need it, and the spec must say why, so neither a missing web interface nor an unneeded one goes
     * unexamined. Skipped while questions are open (the analyst is still asking).
     */
    static String surfacesDeclared(JsonNode spec) {
        if (!spec.path("openQuestions").isEmpty() || spec.path("requirements").isEmpty()) {
            return null;
        }
        JsonNode surfaces = spec.path("surfaces");
        if (!surfaces.isArray() || surfaces.isEmpty()) {
            return "the spec does not say how people reach the product (surfaces: rest-api, web, cli, ...)";
        }
        List<String> problems = new ArrayList<>();
        boolean anyInScope = false;
        for (JsonNode s : surfaces) {
            String kind = s.path("kind").asString("").strip();
            String scope = s.path("scope").asString("").strip();
            if (kind.isEmpty() || s.path("audience").asString("").isBlank()) {
                problems.add("a surface without kind or audience");
            } else if (!scope.equals("in-scope") && !scope.equals("out-of-scope")) {
                problems.add(kind + ": scope must be in-scope or out-of-scope");
            } else if (assumed(s.path("basis").asString(""))) {
                problems.add(kind + " for " + s.path("audience").asString() + " is " + scope
                        + " with no reason: say who needs it or why nobody does, or ask");
            } else if (scope.equals("in-scope")) {
                anyInScope = true;
            }
        }
        if (problems.isEmpty() && !anyInScope) {
            problems.add("no surface is in scope");
        }
        return problems.isEmpty() ? null : String.join("; ", problems);
    }

    /**
     * A basis that gives no reason: blank, a bare "assumed"/"default", or only that the request did not mention
     * it (silence is not a reason; whether anyone needs the surface is).
     */
    public static boolean assumed(String basis) {
        String b = basis.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z ]", " ").replaceAll("\\s+", " ").strip();
        return b.isEmpty() || b.matches("(assumed|assumption|default|by default|n a|none|not mentioned|not requested"
                + "|not mentioned in the request|not requested in the request|not in the request)");
    }

    private String designCoversSpec() {
        JsonNode uncovered = need("design").path("traceability").path("uncovered");
        return uncovered.isArray() && !uncovered.isEmpty() ? "requirements with no design element: " + uncovered : null;
    }

    /** Maximum tasks a plan may add to the graph: keeps cost and review effort bounded. */
    static final int MAX_PLAN_TASKS = 12;

    static String planValid(JsonNode plan, JsonNode spec) {
        JsonNode tasks = plan.path("tasks");
        if (!tasks.isArray() || tasks.isEmpty()) {
            return "the plan has no tasks";
        }
        if (tasks.size() > MAX_PLAN_TASKS) {
            return "the plan has " + tasks.size() + " tasks; at most " + MAX_PLAN_TASKS + " are allowed";
        }
        List<String> problems = new ArrayList<>();
        java.util.Map<String, List<String>> deps = new java.util.LinkedHashMap<>();
        for (JsonNode t : tasks) {
            String id = t.path("id").asString("");
            if (!id.matches("[A-Za-z0-9_-]{1,20}")) {
                problems.add("task id '" + id + "' must be 1-20 letters, digits, '-' or '_'");
            } else if (deps.putIfAbsent(id, t.path("dependsOn").valueStream().map(JsonNode::asString).toList()) != null) {
                problems.add("duplicate task id " + id);
            }
        }
        deps.forEach((id, ds) -> ds.stream().filter(d -> !deps.containsKey(d))
                .forEach(d -> problems.add("task " + id + " depends on unknown task " + d)));
        if (problems.isEmpty() && hasCycle(deps)) {
            problems.add("task dependencies form a cycle");
        }
        java.util.Set<String> delivered = new java.util.HashSet<>();
        tasks.forEach(t -> t.path("requirements").forEach(r -> delivered.add(r.asString())));
        List<String> undelivered = spec.path("requirements").valueStream().map(r -> r.path("id").asString())
                .filter(r -> !delivered.contains(r)).toList();
        if (!undelivered.isEmpty()) {
            problems.add("requirements no task delivers: " + undelivered);
        }
        return problems.isEmpty() ? null : String.join("; ", problems);
    }

    private static boolean hasCycle(java.util.Map<String, List<String>> deps) {
        java.util.Map<String, Integer> state = new java.util.HashMap<>(); // 1 = visiting, 2 = done
        for (String id : deps.keySet()) {
            if (visit(id, deps, state)) {
                return true;
            }
        }
        return false;
    }

    private static boolean visit(String id, java.util.Map<String, List<String>> deps, java.util.Map<String, Integer> state) {
        Integer s = state.get(id);
        if (s != null) {
            return s == 1;
        }
        state.put(id, 1);
        for (String d : deps.getOrDefault(id, List.of())) {
            if (visit(d, deps, state)) {
                return true;
            }
        }
        state.put(id, 2);
        return false;
    }

    private String buildCompiles() throws Exception {
        Path scratch = scratchRoot.resolve("compile-" + System.nanoTime());
        Workspace.copyTree(workspace.root(), scratch);
        try {
            MavenRunner.Result r = maven.run(scratch, 600, "compile");
            return r.ok() ? null : "compilation failed:\n" + r.outputTail();
        } finally {
            Workspace.deleteTree(scratch);
        }
    }

    private String testsPassed() {
        JsonNode t = need("testReport");
        if (t.path("total").asInt() == 0) {
            return "no tests ran";
        }
        int bad = t.path("failures").asInt() + t.path("errors").asInt();
        return bad == 0 ? null : bad + " failing test(s): " + t.path("failed");
    }

    private String acceptanceVerified() {
        JsonNode unverified = need("testReport").path("unverifiedRequirements");
        return unverified.isArray() && !unverified.isEmpty() ? "requirements without passing tests: " + unverified : null;
    }

    private String noBlockingFindings() {
        JsonNode r = need("securityReport");
        int blocking = r.path("blocking").asInt();
        return blocking == 0 ? null : blocking + " blocking finding(s): " + r.path("blockingFindings");
    }

    private String releaseReady() {
        JsonNode checks = need("releaseReadiness").path("checks");
        List<String> failed = new ArrayList<>();
        for (JsonNode c : checks) {
            if (!c.path("passed").asBoolean()) {
                failed.add(c.path("name").asString());
            }
        }
        return failed.isEmpty() ? null : "failed readiness checks: " + failed;
    }
}
