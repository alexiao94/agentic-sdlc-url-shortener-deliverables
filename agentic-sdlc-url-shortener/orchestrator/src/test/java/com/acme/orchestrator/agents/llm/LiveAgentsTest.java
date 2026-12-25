package com.acme.orchestrator.agents.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.OrchestratorService;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.engine.ContextStore;
import com.acme.orchestrator.engine.WorkflowGraph;
import com.acme.orchestrator.model.ScenarioSpec;
import com.acme.orchestrator.model.StageSpec;
import com.acme.orchestrator.support.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Live agents against a scripted model: prompts, tool use under policy, output validation, artifact shape. */
class LiveAgentsTest {

    @TempDir
    Path tmp;

    /**
     * A scripted model. {@code ask} returns a canned reply; {@code runTools} makes the scripted tool calls
     * through the agent's real tool handlers and records what the tools answered.
     */
    static final class FakeLlm implements LlmGateway {
        final List<String> prompts = new ArrayList<>();
        final List<String> systems = new ArrayList<>();
        final List<String> toolResults = new ArrayList<>();
        final Object reply;
        final List<Map.Entry<String, Map<String, String>>> script;

        FakeLlm(Object reply) {
            this(reply, List.of());
        }

        FakeLlm(Object reply, List<Map.Entry<String, Map<String, String>>> script) {
            this.reply = reply;
            this.script = script;
        }

        static FakeLlm calling(List<Map.Entry<String, Map<String, String>>> script) {
            return new FakeLlm(null, script);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> Reply<T> ask(String system, String user, Class<T> schema, long maxTokens) {
            systems.add(system);
            prompts.add(user);
            return new Reply<>((T) reply, "fake-model", 100, 50);
        }

        @Override
        public ToolLoop runTools(String system, String user, List<Tool> tools, int maxTurns) {
            systems.add(system);
            prompts.add(user);
            for (var call : script) {
                Tool tool = tools.stream().filter(t -> t.name().equals(call.getKey())).findFirst().orElseThrow();
                toolResults.add(tool.handler().apply(call.getValue()));
            }
            return new ToolLoop("done", "fake-model", 1000, 500, script.size() + 1);
        }
    }

    static Map.Entry<String, Map<String, String>> call(String tool, String... kv) {
        Map<String, String> args = new java.util.LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            args.put(kv[i], kv[i + 1]);
        }
        return Map.entry(tool, args);
    }

    static final PromptLibrary PROMPTS = PromptLibrary.packaged();
    static final String CONVENTIONS = "# Conventions\n- CONVENTIONS-MARKER: use PostgreSQL.\n";
    static final com.acme.orchestrator.governance.PolicyEngine POLICY = new com.acme.orchestrator.governance.PolicyEngine();

    ContextStore store() {
        return ContextStore.open(tmp.resolve("ctx-" + System.nanoTime() + ".json"));
    }

    AgentContext ctx(ContextStore store, Map<String, String> files, List<String> feedback) {
        return ctx("implement", store, files, feedback);
    }

    AgentContext ctx(String stage, ContextStore store, Map<String, String> files, List<String> feedback) {
        try {
            java.nio.file.Files.writeString(tmp.resolve("conventions.md"), CONVENTIONS);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        var autonomy = new ScenarioSpec.Autonomy(null, null, null,
                Map.of("implementer", List.of("pom.xml", "src/**")), null);
        ScenarioSpec scenario = new ScenarioSpec("t", "t", "Title", "Make links feel safer.", "target",
                "conventions.md", autonomy, List.of(), null, Json.object(), tmp);
        return new AgentContext("r", stage, 2, 1, scenario, files, store, feedback,
                tmp.resolve("scratch-" + System.nanoTime()), Map.of());
    }

    LiveImplementer implementer(LlmGateway llm) {
        return new LiveImplementer(ModelRouter.fixed(llm), PROMPTS, POLICY, null); // run_tests is not scripted here
    }

    @Test
    void toolsWorkOnAPrivateCopyAndEveryWriteIsCheckedByPolicyFirst() {
        var ctx = ctx(store(), Map.of("pom.xml", "<project/>\n", "src/main/java/A.java", "class A {}\n",
                "src/main/resources/db/migration/V1__init.sql", "CREATE TABLE a (id INT);\n"), List.of());
        try (WorkspaceTools tools = new WorkspaceTools(ctx, "implementer-llm", POLICY, null)) {
            assertThat(tools.listFiles("src/main/java/")).contains("src/main/java/A.java").doesNotContain("pom.xml");
            assertThat(tools.readFile("./src\\main\\java\\A.java")).isEqualTo("class A {}\n");
            assertThat(tools.search("class \\w+", "src/")).contains("src/main/java/A.java:1: class A {}");
            assertThat(tools.writeFile("src/main/java/B.java", "class B {}")).startsWith("Written");
            // Outside the write scope, a released migration, a hard-coded secret: rejected, nothing written.
            assertThat(tools.writeFile(".github/workflows/ci.yml", "x")).contains("REJECTED", "CC-001");
            assertThat(tools.writeFile("src/main/resources/db/migration/V1__init.sql", "DROP TABLE a;"))
                    .contains("REJECTED", "CC-002");
            assertThat(tools.writeFile("src/main/java/Cfg.java", "String password = \"hunter2hunter2hunter2\";"))
                    .contains("REJECTED", "SEC-001");
            // A new migration is allowed but flagged for a human.
            assertThat(tools.writeFile("src/main/resources/db/migration/V2__b.sql", "ALTER TABLE a ADD COLUMN n INT;"))
                    .contains("Written", "must approve");
            assertThat(tools.deleteFile("src/main/java/A.java")).startsWith("Deleted");
            assertThatThrownBy(() -> tools.readFile("../outside.txt")).hasMessageContaining("unsafe path");
            assertThat(tools.changes().changes()).extracting(c -> (c.isCreate() ? "A " : c.isDelete() ? "D " : "M ") + c.path())
                    .containsExactly("D src/main/java/A.java", "A src/main/java/B.java",
                            "A src/main/resources/db/migration/V2__b.sql");
            assertThat(tools.changes().changes().get(1).after()).isEqualTo("class B {}\n");
        }
    }

    @Test
    void finishMustCarryValidTraceabilityWhenItIsRequired() {
        try (WorkspaceTools tools = new WorkspaceTools(ctx(store(), Map.of(), List.of()), "implementer-llm", POLICY, null)) {
            assertThat(tools.finish("done", null, true)).startsWith("ERROR").contains("required");
            assertThat(tools.finish("done", "[1,2]", true)).startsWith("ERROR").contains("JSON object");
            assertThat(tools.finished()).isFalse();
            assertThat(tools.finish("done", "{\"REQ-1\":[\"LinkApiIT#creates\"]}", true)).startsWith("Recorded");
            assertThat(tools.traceability().path("REQ-1").get(0).asString()).isEqualTo("LinkApiIT#creates");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"../etc/passwd", "/abs/path", "C:/windows/x", "src/../../x", " "})
    void unsafePathsFromTheModelAreRejected(String path) {
        assertThatThrownBy(() -> LiveImplementer.normalise(path)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aTaskStageImplementsItsPlanTaskAndReturnsAChangeSet() {
        ContextStore store = store();
        store.put("plan", "plan", 1, Map.of(), Json.object().set("tasks", Json.array()
                .add(Json.object().put("id", "T1").put("title", "Schema and repository").put("description", "TASK-MARKER")
                        .set("dependsOn", Json.array()))
                .add(Json.object().put("id", "T2").put("title", "API").set("dependsOn", Json.array().add("T1")))));
        FakeLlm llm = FakeLlm.calling(List.of(
                call("write_file", "path", "src/main/java/LinkRepository.java", "content", "class LinkRepository {}"),
                call("finish", "summary", "repository done")));
        AgentResult r = implementer(llm).execute(ctx("task-T1", store, Map.of("pom.xml", "<project/>\n"), List.of()));
        assertThat(r.artifacts()).containsKey("task.T1");
        assertThat(r.artifacts().get("task.T1").path("files").get(0).asString()).isEqualTo("A src/main/java/LinkRepository.java");
        assertThat(r.changes().changes()).hasSize(1);
        assertThat(llm.prompts.getFirst()).contains("ONE task", "T1 - Schema and repository", "TASK-MARKER", "T2 API");
        assertThat(r.provenance()).containsEntry("turns", "3");
    }

    @Test
    void integrationMapsEveryRequirementToTestsAndCarriesTheFeedback() {
        ContextStore store = store();
        store.put("spec", "requirements", 1, Map.of(), Json.object().put("marker", "SPEC-MARKER"));
        store.put("design", "design", 1, Map.of(), Json.object().put("marker", "DESIGN-MARKER"));
        FakeLlm llm = FakeLlm.calling(List.of(
                call("finish", "summary", "all green"),                                   // rejected: no traceability
                call("write_file", "path", "src/test/java/LinkApiIT.java", "content", "class LinkApiIT {}"),
                call("finish", "summary", "all green", "traceability", "{\"REQ-1\":[\"LinkApiIT#creates\"]}")));
        AgentResult r = implementer(llm).execute(ctx(store, Map.of("src/Existing.java", "class Existing {}"),
                List.of("tests_passed: 1 failing test(s): [HistoryTest#x]", "AMENDMENT: not feedback")));
        assertThat(llm.toolResults.getFirst()).contains("traceability is required");
        assertThat(r.artifacts().get("implementation").path("traceability").path("REQ-1").get(0).asString())
                .isEqualTo("LinkApiIT#creates");
        String prompt = llm.prompts.getFirst();
        assertThat(prompt).contains("SPEC-MARKER", "DESIGN-MARKER", "src/Existing.java", "Earlier attempts FAILED", "HistoryTest#x");
        assertThat(prompt).doesNotContain("class Existing {}", "AMENDMENT: not feedback"); // the agent reads files itself
        assertThat(llm.systems.getFirst()).startsWith(PROMPTS.role("implementer").text()).contains("CONVENTIONS-MARKER");
    }

    @Test
    void anAgentThatNeverCallsFinishFailsTheAttempt() {
        FakeLlm llm = FakeLlm.calling(List.of(call("write_file", "path", "src/A.java", "content", "class A {}")));
        assertThatThrownBy(() -> implementer(llm).execute(ctx(store(), Map.of(), List.of())))
                .hasMessageContaining("without calling finish");
    }

    @Test
    void everyModelOutputRecordsTheModelAndTheHashOfEachPromptFile() {
        FakeLlm llm = FakeLlm.calling(List.of(call("write_file", "path", "src/A.java", "content", "class A {}"),
                call("finish", "summary", "ok", "traceability", "{}")));
        AgentResult r = implementer(llm).execute(ctx(store(), Map.of(), List.of()));
        assertThat(r.provenance()).containsEntry("model", "fake-model").containsEntry("provider", "test")
                .containsEntry("requestedModel", "test:fixed")
                .containsEntry("prompt:implementer", PROMPTS.role("implementer").sha256())
                .containsEntry("conventions:conventions.md", Json.sha256(CONVENTIONS.strip()));
    }

    @Test
    void aPlainRequestBecomesAGovernedRunWithItsWorkflowRecordedInTheRunFolder() throws Exception {
        var service = new OrchestratorService(List.of(), POLICY, null, tmp.resolve("runs").toString(),
                tmp.resolve("svc").toString(), 1);
        var state = service.createFromPrompt("Build a URL shortener\nwith analytics.",
                com.acme.orchestrator.governance.ApprovalGateway.Mode.INBOX, null,
                Path.of("..", "scenarios", "conventions.md"));
        Path workflow = service.paths(state.runId).root().resolve("scenario.yaml");
        ScenarioSpec spec = OrchestratorService.loadScenario(workflow);
        assertThat(state.runId).startsWith("build-");
        assertThat(state.live).isTrue();
        assertThat(spec.requirement()).isEqualTo("Build a URL shortener\nwith analytics.");
        assertThat(spec.title()).isEqualTo("Build a URL shortener");
        assertThat(spec.baseline()).isEqualTo("empty"); // nothing in the target yet: a new service
        assertThat(spec.conventionsPath().orElseThrow()).isAbsolute().endsWith(Path.of("scenarios", "conventions.md"));
        var graph = new WorkflowGraph(spec.stages());
        assertThat(graph.topologicalOrder()).containsSubsequence("requirements", "design", "plan", "implement", "verify", "release");
        assertThat(spec.stages()).filteredOn(s -> s.approval() == StageSpec.ApprovalPolicy.ALWAYS)
                .extracting(StageSpec::id).containsExactly("requirements", "design", "plan", "release");
        assertThat(spec.approvals().decisions()).isNullOrEmpty(); // a person decides every checkpoint
        // With code already in the target, the same request is a change to it.
        java.nio.file.Files.createDirectories(tmp.resolve("svc"));
        java.nio.file.Files.writeString(tmp.resolve("svc/pom.xml"), "<project/>");
        var change = service.createFromPrompt("Add link expiry", com.acme.orchestrator.governance.ApprovalGateway.Mode.INBOX,
                null, Path.of("..", "scenarios", "conventions.md"));
        assertThat(OrchestratorService.loadScenario(service.paths(change.runId).root().resolve("scenario.yaml")).baseline())
                .isEqualTo("target");
        assertThatThrownBy(() -> service.createFromPrompt("  ", com.acme.orchestrator.governance.ApprovalGateway.Mode.INBOX,
                null, null)).hasMessageContaining("empty");
    }

    @Test
    void thePlannerDecomposesTheDesignIntoTasksForTheGraph() {
        ContextStore store = store();
        store.put("spec", "requirements", 1, Map.of(), Json.object().put("marker", "SPEC-MARKER"));
        var plan = new Schemas.Plan("foundation first", List.of(
                new Schemas.PlanTask("T1", "Skeleton", "pom, config, schema", List.of(), List.of("REQ-1"), List.of("pom.xml")),
                new Schemas.PlanTask("T2", "Links API", "create and redirect", List.of("T1"), List.of("REQ-2"), List.of())));
        FakeLlm llm = new FakeLlm(plan);
        AgentResult r = new LivePlanner(ModelRouter.fixed(llm), PROMPTS).execute(ctx("plan", store, Map.of(), List.of()));
        assertThat(r.artifacts().get("plan").path("tasks").get(1).path("dependsOn").get(0).asString()).isEqualTo("T1");
        assertThat(r.provenance()).containsKey("prompt:planner").containsKey("conventions:conventions.md");
        assertThat(llm.prompts.getFirst()).contains("SPEC-MARKER", "(none: new project)");
    }

    @Test
    void theAnalystDecidesWhatToBuildSoItDoesNotGetTheTechConventions() {
        var spec = new Schemas.Spec(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        FakeLlm llm = new FakeLlm(spec);
        AgentResult r = new LiveRequirementsAnalyst(ModelRouter.fixed(llm), PROMPTS).execute(ctx(store(), Map.of(), List.of()));
        assertThat(llm.systems.getFirst()).isEqualTo(PROMPTS.role("requirements-analyst").text())
                .doesNotContain("CONVENTIONS-MARKER");
        assertThat(r.provenance()).containsKey("prompt:requirements-analyst").doesNotContainKey("conventions:conventions.md");
    }

    @Test
    void promptFilesAreLoadedAtStartupAndAMissingOneStopsTheOrchestrator() throws Exception {
        assertThat(PromptLibrary.ROLES).allSatisfy(role -> assertThat(PROMPTS.role(role).text()).isNotBlank());
        Path dir = java.nio.file.Files.createDirectories(tmp.resolve("prompts"));
        java.nio.file.Files.writeString(dir.resolve("requirements-analyst.md"), "analyst");
        java.nio.file.Files.writeString(dir.resolve("architect.md"), "architect");
        java.nio.file.Files.writeString(dir.resolve("planner.md"), "planner");
        assertThatThrownBy(() -> new PromptLibrary(dir.toString())).hasMessageContaining("implementer.md");
        java.nio.file.Files.writeString(dir.resolve("implementer.md"), "  \n");
        assertThatThrownBy(() -> new PromptLibrary(dir.toString())).hasMessageContaining("empty");
        java.nio.file.Files.writeString(dir.resolve("implementer.md"), "edited implementer prompt");
        assertThat(new PromptLibrary(dir.toString()).role("implementer").text()).isEqualTo("edited implementer prompt");
    }

    @Test
    void everyScenarioUsesTheSharedConventionsFile() {
        Path shared = Path.of("..", "scenarios", "conventions.md").toAbsolutePath().normalize();
        for (String s : List.of("greenfield", "brownfield", "ambiguous")) {
            ScenarioSpec spec = OrchestratorService.loadScenario(Path.of("..", "scenarios", s, "scenario.yaml"));
            assertThat(spec.conventionsPath()).as(s).contains(shared);
        }
        assertThat(PromptLibrary.conventions(OrchestratorService.loadScenario(
                Path.of("..", "scenarios", "greenfield", "scenario.yaml"))).orElseThrow().text())
                .contains("PostgreSQL", "Testcontainers");
    }

    @Test
    void analystProducesTheSameSpecShapeAsTheOfflineAgent() {
        var spec = new Schemas.Spec(
                List.of(new Schemas.Requirement("REQ-1", "functional", "must", "Change destination",
                        List.of("PATCH returns 200 with the new url"))),
                List.of(new Schemas.Nfr("NFR-1", "History kept", "forever", "test")),
                List.of("owners are API clients"), List.of("bulk edits"),
                List.of(new Schemas.Surface("rest-api", "API clients", "in-scope", "the request is about API clients")),
                List.of("destination", "history"), List.of());
        ContextStore store = store();
        store.put("approval.clarification", "human:pm", 1, Map.of(), Json.object()
                .put("comment", "block bad domains").set("answers", Json.object().put("Q1", "denylist")));
        FakeLlm llm = new FakeLlm(spec);
        AgentResult r = new LiveRequirementsAnalyst(ModelRouter.fixed(llm), PROMPTS).execute(ctx(store, Map.of("pom.xml", "x"),
                List.of(AgentContext.AMENDMENT_PREFIX + "return 410 for expired links")));
        var out = r.artifacts().get("spec");
        assertThat(out.path("requirements").get(0).path("acceptance").size()).isEqualTo(1);
        assertThat(out.path("keywords").toString()).contains("destination");
        assertThat(out.path("producedBy").asString()).isEqualTo("llm:fake-model");
        assertThat(out.path("ambiguity").toString()).contains("safer"); // deterministic analysis still applied
        assertThat(out.path("quality").path("requirements").asInt()).isEqualTo(1);
        assertThat(out.path("surfaces").get(0).path("kind").asString()).isEqualTo("rest-api");
        assertThat(llm.prompts.getFirst()).contains("return 410 for expired links", "denylist", "block bad domains");
    }

    @Test
    void theAnalystSeesTheClarifiersQuestionsAndWhyItsLastSpecWasRejected() {
        var spec = new Schemas.Spec(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        ContextStore store = store();
        var request = Json.object();
        request.set("openQuestions", Json.array().add(Json.object().put("id", "SURFACE-WEB")
                .put("question", "Do people in a browser need a web interface?")));
        store.put("clarificationRequest", "clarification", 1, Map.of(), request);
        store.put("approval.clarification", "human:pm", 1, Map.of(), Json.object()
                .set("answers", Json.object().put("SURFACE-WEB", "SURFACE-WEB-B")));
        FakeLlm llm = new FakeLlm(spec);
        new LiveRequirementsAnalyst(ModelRouter.fixed(llm), PROMPTS).execute(ctx(store, Map.of(),
                List.of("exit gate failed: surfaces_declared: web for people is out-of-scope with no reason")));
        assertThat(llm.prompts.getFirst()).contains("Do people in a browser need a web interface?", "SURFACE-WEB-B",
                "previous attempt was rejected", "surfaces_declared");
    }

    @Test
    void liveDesignIsCheckedForCoverageOfTheCurrentSpec() {
        ContextStore store = store();
        store.put("spec", "requirements", 1, Map.of(), Json.object().set("requirements", Json.array()
                .add(Json.object().put("id", "REQ-1")).add(Json.object().put("id", "REQ-2"))));
        var design = new Schemas.Design(List.of(new Schemas.DesignComponent("LinkService", "updates", List.of("REQ-1"))),
                List.of("PATCH /api/v1/links/{code}"), List.of(), List.of(), List.of());
        AgentResult r = new LiveArchitect(ModelRouter.fixed(new FakeLlm(design)), PROMPTS).execute(ctx(store, Map.of(), List.of()));
        assertThat(r.artifacts().get("design").path("traceability").path("uncovered").toString()).contains("REQ-2");
    }

    @Test
    void liveModeRunsModelAgentsWithOfflineFallbackAndTheSameWriteScope() {
        ScenarioSpec spec = OrchestratorService.loadScenario(Path.of("..", "scenarios", "brownfield", "scenario.yaml"))
                .live(OrchestratorService.LIVE_AGENTS);
        StageSpec impl = spec.stages().stream().filter(s -> s.id().equals("implement")).findFirst().orElseThrow();
        assertThat(impl.agent()).isEqualTo("implementer-llm");
        assertThat(impl.fallbackAgent()).isEqualTo("implementer");
        assertThat(spec.stages().stream().filter(s -> s.id().equals("verify")).findFirst().orElseThrow().agent())
                .isEqualTo("test-engineer"); // verification is never delegated to the model
        assertThat(spec.autonomyOrDefault().scopeFor("implementer-llm")).containsExactly("pom.xml", "src/**");
        assertThat(spec.autonomyOrDefault().scopeFor("tech-writer")).containsExactly("docs/**");
    }
}
