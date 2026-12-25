package com.acme.orchestrator.governance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.engine.WorkflowGraph;
import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.model.ChangeSet.FileChange;
import com.acme.orchestrator.model.Finding;
import com.acme.orchestrator.model.Finding.Severity;
import com.acme.orchestrator.model.StageSpec;
import com.acme.orchestrator.support.Json;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GovernanceTest {

    @Test
    void waitingForPeopleCountsTimeWhenAnyCheckpointWaitedOnceEvenWhenTwoWaitTogether() {
        // Two tasks waited overnight together (as in a live run), then one more checkpoint waited 10 minutes.
        String[][] log = {
                {"2026-12-24T04:00:00Z", "approval.requested", "task-T1"},
                {"2026-12-24T04:05:00Z", "approval.requested", "task-T2"},
                {"2026-12-24T13:00:00Z", "approval.approve", "task-T1"},
                {"2026-12-24T13:05:00Z", "approval.approve", "task-T2"},
                {"2026-12-24T14:00:00Z", "approval.requested", "release"},
                {"2026-12-24T14:10:00Z", "approval.reject", "release"},
                {"2026-12-24T15:00:00Z", "run.completed", ""}};
        List<tools.jackson.databind.JsonNode> events = java.util.Arrays.stream(log).map(e -> (tools.jackson.databind.JsonNode)
                Json.object().put("ts", e[0]).put("action", e[1]).put("stage", e[2])).toList();
        var m = MetricsCalculator.compute(events, 0);
        // 04:00 to 13:05 (one wait, not 9 h + 9 h) plus 14:00 to 14:10.
        assertThat(m.path("humanWaitMillis").asLong()).isEqualTo((9 * 60 + 5 + 10) * 60_000L);
        assertThat(m.path("endToEndMillis").asLong()).isEqualTo(11 * 3_600_000L);
        assertThat(m.path("humanWaitMillis").asLong()).isLessThanOrEqualTo(m.path("endToEndMillis").asLong());
    }

    static StageSpec s(String id, String... deps) {
        return new StageSpec(id, "agent", null, List.of(deps), null, null, null, null, null, null, null);
    }

    @Nested
    class Graph {
        @Test
        void rejectsCyclesUnknownDependenciesAndDuplicateIds() {
            assertThatThrownBy(() -> new WorkflowGraph(List.of(s("a", "b"), s("b", "a")))).hasMessageContaining("cycle");
            assertThatThrownBy(() -> new WorkflowGraph(List.of(s("a", "zzz")))).hasMessageContaining("unknown stage");
            assertThatThrownBy(() -> new WorkflowGraph(List.of(s("a"), s("a")))).hasMessageContaining("Duplicate");
        }

        @Test
        void reopenMayOnlyTargetUpstreamStages() {
            StageSpec bad = new StageSpec("a", "x", null, List.of(), null, null, null, null, null, null,
                    new StageSpec.FailurePolicy("b", null, 1));
            assertThatThrownBy(() -> new WorkflowGraph(List.of(bad, s("b", "a")))).hasMessageContaining("upstream");
        }

        @Test
        void ordersAndNavigatesTheGraph() {
            WorkflowGraph g = new WorkflowGraph(List.of(s("d", "b", "c"), s("b", "a"), s("c", "a"), s("a")));
            List<String> order = g.topologicalOrder();
            assertThat(order.indexOf("a")).isLessThan(order.indexOf("b"));
            assertThat(order.indexOf("c")).isLessThan(order.indexOf("d"));
            assertThat(g.downstreamOf("a")).containsExactlyInAnyOrder("b", "c", "d");
            assertThat(g.upstreamOf("d")).containsExactlyInAnyOrder("a", "b", "c");
        }

        @Test
        void insertionKeepsTheGraphValid() {
            WorkflowGraph g = new WorkflowGraph(List.of(s("a"), s("b", "a")));
            g.insertBefore("a", s("clarify"));
            assertThat(g.topologicalOrder()).containsExactly("clarify", "a", "b");
            assertThatThrownBy(() -> g.addDependency("clarify", "b")).hasMessageContaining("cycle");
            assertThat(g.stage("clarify").dependsOn()).isEmpty(); // failed edit rolled back
        }
    }

    @Test
    void approvalRequestsAreShownAsReadableSummariesNotRawJson() {
        var details = Json.object();
        var spec = Json.object();
        spec.set("requirements", Json.array().add(Json.object().put("id", "REQ-1").put("priority", "must")
                .put("statement", "Create a short link")));
        details.set("spec", spec);
        var plan = Json.object().put("summary", "foundation first");
        plan.set("tasks", Json.array().add(Json.object().put("id", "T1").put("title", "Skeleton")
                .set("dependsOn", Json.array())));
        details.set("plan", plan);
        var q = Json.object().put("id", "Q1").put("question", "What does safer mean?").put("recommended", "A");
        q.set("options", Json.array().add(Json.object().put("id", "A").put("label", "Block bad domains").put("impact", "low")));
        var clar = Json.object();
        clar.set("openQuestions", Json.array().add(q));
        details.set("questions", clar);
        details.set("diff", Json.object().put("filesChanged", 3).put("linesAdded", 40).put("linesRemoved", 2));
        String text = ApprovalGateway.render(details);
        assertThat(text).contains("REQ-1 [must] Create a short link", "T1 Skeleton", "Q1: What does safer mean?",
                "A) Block bad domains", "recommended: A", "3 file(s), +40 -2 lines");
        assertThat(text).doesNotContain("{\"");
    }

    @Nested
    class Policy {
        final PolicyEngine policy = new PolicyEngine();
        final List<String> scope = List.of("pom.xml", "src/**");

        List<Finding> eval(FileChange... changes) {
            return policy.evaluate("implementer", new ChangeSet(List.of(changes)), scope, 100);
        }

        @Test
        void aTestThatReadsTheGeneratedDocsIsBlockedButReadmeAndCommentsAreFine() {
            String readsDocs = """
                    class OperatorDocumentationIT {
                        @Test void configurationIsDocumented() throws Exception {
                            String doc = Files.readString(Path.of("docs/CONFIGURATION.md"));
                        }
                    }
                    """;
            assertThat(eval(new FileChange("src/test/java/a/OperatorDocumentationIT.java", null, readsDocs)))
                    .extracting(Finding::rule, Finding::severity, Finding::line)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple("TST-001", Severity.BLOCK, 3));
            assertThat(eval(new FileChange("src/test/java/a/B.java", null, "var d = Path.of(\"docs\", \"API.md\");")))
                    .extracting(Finding::rule).containsExactly("TST-001");

            String fine = """
                    // docs/CONFIGURATION.md is generated from application.yml, so this test reads that instead.
                    class OperatorDocumentationIT {
                        String readme = Files.readString(Path.of("README.md"));
                        String yml = new ClassPathResource("application.yml").getPath();
                        String doc = "see docsite/";
                    }
                    """;
            assertThat(eval(new FileChange("src/test/java/a/OperatorDocumentationIT.java", null, fine))).isEmpty();
            // Only tests: production code may name docs/ (e.g. serving them).
            assertThat(eval(new FileChange("src/main/java/a/Docs.java", null, "String p = \"docs/API.md\";"))).isEmpty();
        }

        @Test
        void enforcesWriteScopeAndBlocksTraversal() {
            assertThat(eval(new FileChange(".github/workflows/x.yml", null, "x")))
                    .extracting(Finding::rule, Finding::severity).containsExactly(org.assertj.core.groups.Tuple.tuple("CC-001", Severity.BLOCK));
            assertThat(eval(new FileChange("../outside.txt", null, "x"))).extracting(Finding::severity)
                    .containsExactly(Severity.CRITICAL);
        }

        @Test
        void dependenciesOffTheAllowlistNeedApprovalEvenInANewProject() {
            PolicyEngine withAllowlist = new PolicyEngine(List.of("org.springframework.boot:spring-boot-starter-webmvc",
                    "org.testcontainers:*"));
            String pom = """
                    <project><parent><groupId>org.springframework.boot</groupId><artifactId>parent</artifactId></parent>
                      <dependencies>
                        <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-webmvc</artifactId></dependency>
                        <dependency><groupId>org.testcontainers</groupId><artifactId>testcontainers-postgresql</artifactId></dependency>
                        <dependency>
                          <groupId>com.example</groupId>
                          <artifactId>left-pad</artifactId>
                        </dependency>
                      </dependencies>
                      <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>x</artifactId></plugin></plugins></build>
                    </project>""";
            var created = withAllowlist.evaluate("implementer", new ChangeSet(List.of(new FileChange("pom.xml", null, pom))),
                    scope, 100);
            assertThat(created).extracting(Finding::rule, Finding::severity, Finding::message).containsExactly(
                    org.assertj.core.groups.Tuple.tuple("CC-006", Severity.APPROVAL, "Dependency not on the allowlist: com.example:left-pad"));
            // A dependency that was already there is not flagged again when the POM changes.
            var changed = withAllowlist.evaluate("implementer", new ChangeSet(List.of(new FileChange("pom.xml", pom,
                    pom.replace("<project>", "<project><version>2</version>")))), scope, 100);
            assertThat(changed).extracting(Finding::rule).containsExactly("CC-003");
            // No allowlist configured: the rule is off.
            assertThat(eval(new FileChange("pom.xml", null, pom))).isEmpty();
        }

        @Test
        void theAllowlistInApplicationYmlReachesThePolicyEngine() throws Exception {
            var env = new org.springframework.core.env.StandardEnvironment();
            new org.springframework.boot.env.YamlPropertySourceLoader()
                    .load("application", new org.springframework.core.io.ClassPathResource("application.yml"))
                    .forEach(env.getPropertySources()::addLast);
            PolicyEngine configured = new PolicyEngine(env);
            String pom = "<project><dependencies>"
                    + "<dependency><groupId>org.postgresql</groupId><artifactId>postgresql</artifactId></dependency>"
                    + "<dependency><groupId>com.h2database</groupId><artifactId>h2</artifactId></dependency>"
                    + "<dependency><groupId>com.example</groupId><artifactId>left-pad</artifactId></dependency>"
                    + "</dependencies></project>";
            assertThat(configured.evaluate("implementer", new ChangeSet(List.of(new FileChange("pom.xml", null, pom))),
                    scope, 100)).extracting(Finding::message).containsExactly("Dependency not on the allowlist: com.example:left-pad");
        }

        @Test
        void releasedMigrationsAreImmutableNewOnesNeedApproval() {
            String m = "src/main/resources/db/migration/";
            assertThat(eval(new FileChange(m + "V1__a.sql", "CREATE TABLE a (id INT);", "CREATE TABLE a (id BIGINT);")))
                    .extracting(Finding::severity).contains(Severity.BLOCK);
            assertThat(eval(new FileChange(m + "V2__b.sql", null, "ALTER TABLE a ADD COLUMN n INT;")))
                    .extracting(Finding::rule, Finding::severity).containsExactly(org.assertj.core.groups.Tuple.tuple("CC-002", Severity.APPROVAL));
        }

        @Test
        void detectsSecretsAndPersonalDataInAddedLinesOnly() {
            assertThat(eval(new FileChange("src/main/java/A.java", null, "String apiKey = \"sk_live_abcdefghijklmnop\";")))
                    .extracting(Finding::rule).contains("SEC-001");
            assertThat(eval(new FileChange("src/main/resources/db/migration/V9__x.sql", null,
                    "ALTER TABLE clicks ADD COLUMN ip_address VARCHAR(45);"))).extracting(Finding::rule).contains("CMP-001");
            assertThat(eval(new FileChange("src/main/java/A.java", null, "log.info(\"ip={}\", request.getRemoteAddr());")))
                    .extracting(Finding::rule).contains("CMP-002");
            // Placeholders and comments are not secrets.
            assertThat(eval(new FileChange("src/main/resources/application.yml", null,
                    "secret: \"${SHORTENER_SECRET:dev-only-secret}\"\n# password: \"not-a-real-one-123\""))).isEmpty();
        }

        @Test
        void protectsExistingTests() {
            String before = "@Test void a(){} @Test void b(){}";
            assertThat(eval(new FileChange("src/test/java/T.java", before, "@Test void a(){}")))
                    .extracting(Finding::rule, Finding::severity).containsExactly(org.assertj.core.groups.Tuple.tuple("CC-005", Severity.APPROVAL));
            assertThat(eval(new FileChange("src/test/java/T.java", before, "@Disabled " + before)))
                    .extracting(Finding::severity).contains(Severity.BLOCK);
        }

        @Test
        void largeChangesNeedApproval() {
            assertThat(eval(new FileChange("src/main/java/Big.java", null, "x\n".repeat(150))))
                    .extracting(Finding::rule).containsExactly("CC-004");
        }

        @Test
        void browserCodeIsScannedForXssSinksInlineCodeThirdPartyAssetsAndStoredKeys() {
            var findings = policy.scanTree(Map.of(
                    "src/main/resources/static/ui/assets/app.js", String.join("\n",
                            "// never use el.innerHTML = value here",
                            "out.textContent = link.targetUrl;",
                            "row.innerHTML = '<td>' + link.targetUrl + '</td>';",
                            "sessionStorage.setItem('apiKey', key);",
                            "localStorage.setItem('apiKey', key);",
                            "eval(code);"),
                    "src/main/resources/static/index.html", String.join("\n",
                            "<script type=\"module\" src=\"/ui/assets/app.js\"></script>",
                            "<script>alert(1)</script>",
                            "<button onclick=\"go()\">Go</button>",
                            "<link rel=\"stylesheet\" href=\"https://cdn.example.com/x.css\">")));
            assertThat(findings).extracting(Finding::rule, Finding::line).containsExactlyInAnyOrder(
                    org.assertj.core.groups.Tuple.tuple("WEB-001", 3), org.assertj.core.groups.Tuple.tuple("WEB-005", 5),
                    org.assertj.core.groups.Tuple.tuple("WEB-002", 6), org.assertj.core.groups.Tuple.tuple("WEB-003", 2),
                    org.assertj.core.groups.Tuple.tuple("WEB-003", 3), org.assertj.core.groups.Tuple.tuple("WEB-004", 4));
        }

        @Test
        void securityReviewScansTheWholeTreeIncludingPreExistingCode() {
            var findings = policy.scanTree(Map.of(
                    "src/main/java/Repo.java", "jdbc.query(\"SELECT * FROM t WHERE id = \" + id);",
                    "src/main/java/Codes.java", "// new Random() is not used here\nRandom r = new java.util.Random();",
                    "src/test/java/T.java", "Random r = new Random(42); // tests may use seeded randomness"));
            assertThat(findings).extracting(Finding::rule, Finding::line).containsExactlyInAnyOrder(
                    org.assertj.core.groups.Tuple.tuple("SEC-002", 1), org.assertj.core.groups.Tuple.tuple("SEC-003", 2));
        }

        @Test
        void sqlBuiltFromVariablesIsBlockedButConstantColumnListsAreNot() {
            // Found in a live run: a constant column list with named bind parameters was flagged and cost a cycle.
            var findings = policy.scanTree(Map.of("src/main/java/a/Repo.java", String.join("\n",
                    "jdbc.query(\"SELECT \" + COLUMNS + \" FROM api_keys WHERE key_hash = :keyHash\", params, MAPPER);",
                    "jdbc.query(\"SELECT * FROM links WHERE code = '\" + code + \"'\", MAPPER);",
                    "jdbc.update(\"DELETE FROM \" + table() + \" WHERE id = ?\", id);",
                    "jdbc.query(\"select id from \" + TABLE + \" where x = :x\", p, M);")));
            assertThat(findings).filteredOn(f -> f.rule().equals("SEC-002")).extracting(Finding::line)
                    .containsExactly(2, 3); // a variable and a method call; the two constants pass
        }
    }

    @Nested
    class Audit {
        @TempDir
        Path tmp;

        @Test
        void hashChainDetectsEditsAndDeletions() throws Exception {
            Path file = tmp.resolve("audit.jsonl");
            AuditLog log = new AuditLog(file);
            log.record("r1", "a", "system", "stage.started", Map.of());
            log.record("r1", "a", "human:alice", "approval.approve", Map.of("comment", "ok"));
            log.record("r1", "a", "system", "stage.succeeded", Map.of());
            assertThat(AuditLog.verify(file)).isEmpty();

            // A reopened log continues the same chain.
            new AuditLog(file).record("r1", null, "system", "run.completed", Map.of());
            assertThat(AuditLog.verify(file)).isEmpty();

            List<String> lines = Files.readAllLines(file);
            Files.write(file, List.of(lines.get(0), lines.get(1).replace("alice", "mallory"), lines.get(2), lines.get(3)));
            assertThat(AuditLog.verify(file)).get().asString().contains("seq 2");

            Files.write(file, List.of(lines.get(0), lines.get(2), lines.get(3)));
            assertThat(AuditLog.verify(file)).isPresent();
        }

        @Test
        void twoWritersOnOneLogKeepOneChain() throws Exception {
            // The running coordinator holds its log open while a person stops the run from the console, which
            // records through its own AuditLog: before the fix both wrote seq 152 after 151, forking the chain.
            Path file = tmp.resolve("audit.jsonl");
            AuditLog run = new AuditLog(file);
            AuditLog console = new AuditLog(file);
            run.record("r1", "implement", "agent:implementer", "stage.started", Map.of());
            console.record("r1", null, "human:alex", "killswitch.engaged", Map.of());
            run.record("r1", null, "system", "run.safe_stop", Map.of());
            run.record("r1", null, "system", "run.safe_stopped", Map.of());
            console.record("r1", null, "human:alex", "killswitch.cleared", Map.of());
            assertThat(AuditLog.verify(file)).isEmpty();
            assertThat(AuditLog.read(file)).extracting(e -> e.get("seq").asLong()).containsExactly(1L, 2L, 3L, 4L, 5L);

            // And racing: four threads, two writers each, 50 events apiece.
            List<AuditLog> writers = List.of(run, console, new AuditLog(file), new AuditLog(file));
            var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
            for (AuditLog w : writers) {
                pool.submit(() -> {
                    for (int i = 0; i < 50; i++) {
                        w.record("r1", null, "system", "tick", Map.of("i", i));
                    }
                });
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(AuditLog.verify(file)).isEmpty();
            assertThat(AuditLog.read(file)).hasSize(205);
        }
    }
}
