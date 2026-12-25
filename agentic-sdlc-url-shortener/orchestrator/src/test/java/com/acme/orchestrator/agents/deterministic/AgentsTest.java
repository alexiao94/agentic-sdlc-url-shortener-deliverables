package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.OrchestratorService;
import com.acme.orchestrator.engine.ContextStore;
import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.engine.WorkflowGraph;
import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.model.ScenarioSpec;
import com.acme.orchestrator.support.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

class AgentsTest {

    @Test
    void aRequirementCanBeTracedToAWholeTestClassAsLongAsEveryTestInItPassed() {
        Map<String, String> outcomes = Map.of(
                "WebLoginIT#signsIn", "PASSED", "WebLoginIT#rejectsBadPassword", "PASSED",
                "WebLoginIT$Lockout#locksAfterFive", "PASSED",
                "RateLimitIT#limits", "PASSED", "RateLimitIT#resets", "FAILED",
                "SlowIT#measures", "SKIPPED",
                "MixedIT#a", "PASSED", "MixedIT#b", "SKIPPED");
        // One test, by name: must have passed.
        assertThat(TestEngineer.passes("WebLoginIT#signsIn", outcomes)).isTrue();
        assertThat(TestEngineer.passes("RateLimitIT#resets", outcomes)).isFalse();
        assertThat(TestEngineer.passes("WebLoginIT#noSuchTest", outcomes)).isFalse();
        // A whole class, as in a requirement that says "WebLoginIT passes unchanged": nested classes count, and
        // one failure sinks it.
        assertThat(TestEngineer.passes("WebLoginIT", outcomes)).isTrue();
        assertThat(TestEngineer.passes("RateLimitIT", outcomes)).isFalse();
        // Skipped tests prove nothing either way: a class needs at least one test that passed.
        assertThat(TestEngineer.passes("SlowIT", outcomes)).isFalse();
        assertThat(TestEngineer.passes("MixedIT", outcomes)).isTrue();
        // No partial names: 'Web' is not 'WebLoginIT', and a class that never ran proves nothing.
        assertThat(TestEngineer.passes("Web", outcomes)).isFalse();
        assertThat(TestEngineer.passes("WebLogin", outcomes)).isFalse();
        assertThat(TestEngineer.passes("GoneIT", outcomes)).isFalse();
        assertThat(TestEngineer.passes(" ", outcomes)).isFalse();
    }

    static final Path SCENARIOS = Path.of("..", "scenarios").toAbsolutePath().normalize();
    static final Map<String, String> V1 = Workspace.tree(SCENARIOS.resolve("greenfield/changeset"));

    @TempDir
    Path tmp;

    AgentContext ctx(ScenarioSpec scenario, Map<String, String> files, ContextStore store) {
        return new AgentContext("r", "s", 1, 1, scenario, files, store, List.of(), tmp.resolve("scratch"), Map.of());
    }

    @Test
    void aSchemaChangeApprovedOnThePlanTaskThatWroteItCountsForTheRelease() {
        var store = ContextStore.open(tmp.resolve("approvals.json"));
        assertThat(ReleaseManager.migrationApproved(ctx(null, Map.of(), store))).isFalse();
        store.put("approval.plan", "human", 1, Map.of(), Json.object().put("decision", "APPROVE"));
        assertThat(ReleaseManager.migrationApproved(ctx(null, Map.of(), store))).isFalse(); // the plan is not the code
        store.put("approval.task-T1", "human", 1, Map.of(), Json.object().put("decision", "REJECT"));
        assertThat(ReleaseManager.migrationApproved(ctx(null, Map.of(), store))).isFalse();
        store.put("approval.task-T1", "human", 2, Map.of(), Json.object().put("decision", "APPROVE"));
        assertThat(ReleaseManager.migrationApproved(ctx(null, Map.of(), store))).isTrue();
        var single = ContextStore.open(tmp.resolve("single.json"));   // no plan: the implement stage's checkpoint
        single.put("approval.implement", "human", 1, Map.of(), Json.object().put("decision", "APPROVE"));
        assertThat(ReleaseManager.migrationApproved(ctx(null, Map.of(), single))).isTrue();
    }

    @Test
    void securityReviewAcceptsEitherProtectionDesignButNeverAnOpenManagementApi() {
        String controller = "@RestController\n@RequestMapping(\"/api/v1/links\")\nclass LinkController {}\n";
        String filterChain = """
                @Bean SecurityFilterChain api(HttpSecurity http) throws Exception {
                    return http.authorizeHttpRequests(a -> a
                            .requestMatchers("/{code}", "/actuator/health/**").permitAll()
                            .requestMatchers("/api/**").authenticated()
                            .anyRequest().denyAll()).build();
                }""";
        String api = "src/main/java/a/LinkController.java";
        String sec = "src/main/java/a/SecurityConfig.java";
        // The lightweight replay design: an interceptor on /api/**.
        assertThat(SecurityReviewer.managementApiProtected(V1)).isTrue();
        // The production design: Spring Security.
        assertThat(SecurityReviewer.managementApiProtected(Map.of(api, controller, sec, filterChain))).isTrue();
        assertThat(SecurityReviewer.managementApiProtected(Map.of(api, controller,
                sec, "SecurityFilterChain c = http.authorizeHttpRequests(a -> a.anyRequest().hasRole(\"CLIENT\"));"))).isTrue();
        // Unprotected, or explicitly opened.
        assertThat(SecurityReviewer.managementApiProtected(Map.of(api, controller))).isFalse();
        assertThat(SecurityReviewer.managementApiProtected(Map.of(api, controller, sec, filterChain.replace(
                ".requestMatchers(\"/api/**\").authenticated()", ".requestMatchers(\"/api/**\").permitAll()")))).isFalse();
        assertThat(SecurityReviewer.managementApiProtected(Map.of(api,
                "@RestController class C { @PostMapping(\"/api/v1/keys\") void issue() {} }"))).isFalse();
        // A comment that mentions the pattern is not protection, and code outside src/main/java does not count.
        assertThat(SecurityReviewer.managementApiProtected(Map.of(api, controller,
                "src/test/java/a/T.java", filterChain))).isFalse();
    }

    @Test
    void securityReviewUsesTheConfiguredDependencyAllowlist() {
        var policy = new com.acme.orchestrator.governance.PolicyEngine(List.of("org.springframework.boot:*", "com.h2database:h2"));
        var reviewer = new SecurityReviewer(policy);
        String pom = V1.get("pom.xml").replace("</dependencies>",
                "<dependency><groupId>com.example</groupId><artifactId>left-pad</artifactId></dependency></dependencies>");
        Map<String, String> tree = new java.util.HashMap<>(V1);
        tree.put("pom.xml", pom);
        AgentResult r = reviewer.execute(ctx(OrchestratorService.loadScenario(SCENARIOS.resolve("greenfield/scenario.yaml")),
                tree, ContextStore.open(tmp.resolve("sec.json"))));
        assertThat(r.findings()).extracting(f -> f.rule() + " " + f.message())
                .containsExactly("SEC-012 Dependency 'com.example:left-pad' is not on the allowlist");
        assertThat(r.artifacts().get("securityReport").path("blocking").asInt()).isZero();
    }

    @Test
    void aSurfaceTheAnalystGaveNoReasonForBecomesItsOwnQuestionDefaultingToLeaveItOut() {
        var spec = Json.object();
        spec.set("requirements", Json.array().add(Json.object().put("id", "REQ-1")));
        spec.set("surfaces", Json.array()
                .add(Json.object().put("kind", "rest-api").put("audience", "developers").put("scope", "in-scope")
                        .put("basis", "the request asks for core APIs"))
                .add(Json.object().put("kind", "web").put("audience", "people in a browser").put("scope", "out-of-scope")
                        .put("basis", "assumed")));
        var questions = ClarificationAgent.surfaceQuestions(spec);
        assertThat(questions).hasSize(1);
        assertThat(questions.get(0).path("id").asString()).isEqualTo("SURFACE-WEB");
        assertThat(questions.get(0).path("question").asString()).isEqualTo("Do people in a browser need a web interface?");
        assertThat(questions.get(0).path("recommended").asString()).isEqualTo("SURFACE-WEB-A");
        assertThat(questions.get(0).path("options").get(0).path("label").asString()).isEqualTo("No, leave it out");

        spec.remove("surfaces");
        assertThat(ClarificationAgent.surfaceQuestions(spec).get(0).path("id").asString()).isEqualTo("SURFACE");
        spec.set("openQuestions", Json.array().add(Json.object().put("id", "Q1")));
        assertThat(ClarificationAgent.surfaceQuestions(spec)).isEmpty(); // the analyst's own questions come first
    }

    @Test
    void theConfigurationReferenceComesFromThePropertiesRecordIncludingRequiredSecretsAndNestedSettings() {
        String properties = """
                package com.acme.shortener.config;

                @Validated
                @ConfigurationProperties("shortener")
                public record ShortenerProperties(
                        @NotBlank String baseUrl,
                        @NotBlank String analyticsSecret,
                        @NotBlank String apiKeyPepper,
                        String bootstrapApiKey,
                        @Valid @NotNull @DefaultValue RateLimit rateLimit,
                        @NotNull @DefaultValue("10m") Duration redirectCacheTtl,
                        @NotNull @DefaultValue({"api", "healthz", "app"})
                        List<String> reservedAliases,
                        @Valid @NotNull @DefaultValue Web web) {

                    public ShortenerProperties(String baseUrl, String analyticsSecret, String apiKeyPepper) {
                        this(baseUrl, analyticsSecret, apiKeyPepper, null, null, null, null, null);
                    }

                    public record RateLimit(
                            @Positive @DefaultValue("60") int writePerMinute,
                            @Positive @DefaultValue("600") int readPerMinute) {
                    }

                    public record Web(
                            @NotNull @DefaultValue("30m") Duration sessionIdleTimeout,
                            @DefaultValue("true") boolean cookieSecure) {
                    }
                }
                """;
        String yml = """
                shortener:
                  base-url: http://localhost:8080
                  # analytics-secret and api-key-pepper are required and have no defaults:
                  # set SHORTENER_ANALYTICS_SECRET and SHORTENER_API_KEY_PEPPER.
                  web:
                    session-idle-timeout: 15m
                server:
                  forward-headers-strategy: native
                  tomcat:
                    remoteip:
                      internal-proxies: ${SHORTENER_TRUSTED_PROXIES:10\\.\\d+\\.\\d+\\.\\d+}
                management:
                  endpoints:
                    web:
                      exposure:
                        include: [health, info]
                  metrics:
                    distribution:
                      percentiles-histogram:
                        "[http.server.requests]": true
                """;
        String md = ConfigurationReference.markdown(Map.of(
                "src/main/java/com/acme/shortener/config/ShortenerProperties.java", properties,
                "src/main/resources/application.yml", yml));

        // The secrets are required, with their environment variables, though application.yml never names them.
        assertThat(md).contains("## Required",
                "| `shortener.analytics-secret` | `SHORTENER_ANALYTICS_SECRET` | String | not blank |",
                "| `shortener.api-key-pepper` | `SHORTENER_API_KEY_PEPPER` | String | not blank |");
        // Optional: defaults from the record, overridden by application.yml; nested records flattened.
        assertThat(md).contains("| `shortener.base-url` | `SHORTENER_BASE_URL` | String | `http://localhost:8080` |",
                "| `shortener.bootstrap-api-key` | `SHORTENER_BOOTSTRAP_API_KEY` | String | none |",
                "| `shortener.rate-limit.write-per-minute` | `SHORTENER_RATE_LIMIT_WRITE_PER_MINUTE` | int | `60` |",
                "| `shortener.redirect-cache-ttl` | `SHORTENER_REDIRECT_CACHE_TTL` | Duration | `10m` |",
                "| `shortener.reserved-aliases` | `SHORTENER_RESERVED_ALIASES` | List<String> | `api,healthz,app` |",
                "| `shortener.web.session-idle-timeout` | `SHORTENER_WEB_SESSION_IDLE_TIMEOUT` | Duration | `15m` |",
                "| `shortener.web.cookie-secure` | `SHORTENER_WEB_COOKIE_SECURE` | boolean | `true` |");
        // Spring Boot's own settings in application.yml are listed too, with the variable a placeholder reads.
        assertThat(md).contains("## Other settings",
                "| `server.forward-headers-strategy` | `SERVER_FORWARD_HEADERS_STRATEGY` | `native` |",
                "| `server.tomcat.remoteip.internal-proxies` | `SHORTENER_TRUSTED_PROXIES` | `10\\.\\d+\\.\\d+\\.\\d+` |",
                "| `management.endpoints.web.exposure.include` | `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE` | `health,info` |",
                "| `management.metrics.distribution.percentiles-histogram.[http.server.requests]` | — | `true` |");
        assertThat(md.substring(md.indexOf("## Other settings"))).doesNotContain("shortener.");
        // The old line-by-line reading turned a YAML comment into a property.
        assertThat(md).doesNotContain("# analytics-secret and").doesNotContain("shortener.base-url` | String | none");
    }

    @Test
    void ambiguityDetectorFlagsVagueUnmeasuredLanguage() {
        var issues = AmbiguityDetector.analyze(
                "Our links feel unsafe and we need better insight. Redirects must take under 50 ms at p99.");
        assertThat(issues).extracting(AmbiguityDetector.Issue::term).contains("feel", "unsafe", "better", "insight");
        assertThat(AmbiguityDetector.analyze("The API must be fast: p99 under 50 ms.")).isEmpty(); // quantified
        assertThat(AmbiguityDetector.score("Make it better. Return 404 for unknown codes.")).isEqualTo(0.5);
    }

    @Test
    void impactAnalysisTracesTheRealCodebase() throws Exception {
        ContextStore store = ContextStore.open(tmp.resolve("ctx.json"));
        store.put("spec", "requirements", 1, Map.of(), Json.object().set("keywords", Json.array().add("cache").add("disable")));
        AgentResult r = new ImpactAnalyzer().execute(ctx(null, V1, store));
        JsonNode impact = r.artifacts().get("impact");
        List<String> impacted = impact.path("impacted").valueStream().map(i -> i.path("class").asString()).toList();
        assertThat(impacted).contains("LinkService", "LruCache", "LinkRepository", "LinkController", "RedirectController");
        assertThat(impact.path("tables").valueStream().map(JsonNode::asString).toList()).contains("links");
        assertThat(impact.path("endpoints").toString()).contains("DELETE /api/v1/links/{code}");
        assertThat(impact.path("dataFlow").toString()).contains("RedirectController -> LinkService -> LinkRepository");
        assertThat(impact.path("risk").asString()).isEqualTo("HIGH");
    }

    @Test
    void documentationIsGeneratedFromSource() throws Exception {
        ContextStore store = ContextStore.open(tmp.resolve("ctx.json"));
        store.put("spec", "requirements", 1, Map.of(), Json.object().put("title", "v1")
                .set("requirements", Json.array().add(Json.object().put("id", "REQ-1").put("statement", "Shorten"))));
        AgentResult r = new DocumentationWriter().execute(ctx(null, V1, store));
        String api = r.changes().changes().stream().filter(c -> c.path().equals("docs/API.md")).findFirst().orElseThrow().after();
        assertThat(api).contains("| POST | `/api/v1/links` |", "| GET | `/{code}` |", "`alias_taken`", "UNPROCESSABLE_CONTENT",
                "302 rather than 301");
        assertThat(api).doesNotContain("/**", "{code}}");
        assertThat(r.changes().changes()).extracting(ChangeSet.FileChange::path).allMatch(p -> p.startsWith("docs/"));
    }

    @Test
    void replaceOperationsMustMatchExactlyOnce() throws Exception {
        Files.createDirectories(tmp);
        ScenarioSpec spec = new ScenarioSpec("t", "t", "t", "r", "target", null, null, List.of(), null,
                Json.YAML.readTree("""
                        implement:
                          traceability: {}
                          attempts:
                            - operations:
                                - { op: replace, path: pom.xml, find: "<version>", with: "x" }
                        """), tmp);
        assertThatThrownBy(() -> new ReplayImplementer().execute(ctx(spec, V1, ContextStore.open(tmp.resolve("c.json")))))
                .hasMessageContaining("exactly once");
    }

    /** CI guard: every scenario parses, its graph is valid, and every replay attempt applies cleanly. */
    @ParameterizedTest
    @ValueSource(strings = {"greenfield", "brownfield", "ambiguous"})
    void scenarioFilesAreConsistent(String name) throws Exception {
        ScenarioSpec spec = OrchestratorService.loadScenario(SCENARIOS.resolve(name).resolve("scenario.yaml"));
        new WorkflowGraph(spec.stages());
        assertThat(spec.replay().path("implement").path("traceability").isObject()).isTrue();
        int attempts = spec.replay().path("implement").path("attempts").size();
        Map<String, String> baseline = switch (name) {
            case "greenfield" -> Map.of();
            case "brownfield" -> V1;
            default -> applyAll(OrchestratorService.loadScenario(SCENARIOS.resolve("brownfield/scenario.yaml")), V1);
        };
        for (int i = 1; i <= attempts; i++) {
            var c = new AgentContext("r", "implement", i, 1, spec, baseline, ContextStore.open(tmp.resolve(name + i + ".json")),
                    List.of(), tmp, Map.of());
            assertThat(new ReplayImplementer().execute(c).changes().isEmpty()).isFalse();
        }
    }

    private Map<String, String> applyAll(ScenarioSpec spec, Map<String, String> base) throws Exception {
        int last = spec.replay().path("implement").path("attempts").size();
        var c = new AgentContext("r", "implement", last, 1, spec, base, ContextStore.open(tmp.resolve("base.json")),
                List.of(), tmp, Map.of());
        Map<String, String> out = new java.util.TreeMap<>(base);
        for (ChangeSet.FileChange f : new ReplayImplementer().execute(c).changes().changes()) {
            if (f.isDelete()) {
                out.remove(f.path());
            } else {
                out.put(f.path(), f.after());
            }
        }
        return out;
    }
}
