package com.acme.orchestrator.governance;

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.model.Finding;
import com.acme.orchestrator.model.Finding.Severity;
import org.springframework.stereotype.Component;

/**
 * Policy guardrails. Two layers:
 * <ol>
 *   <li>{@link #evaluate}: write-time guardrails the coordinator applies to
 *       every ChangeSet before it touches the workspace (agents cannot bypass
 *       them): change control, secrets and personal data.</li>
 *   <li>{@link #scanTree}: every content rule over the whole tree, used by the
 *       security-review stage, whose failure loops back to implementation.</li>
 * </ol>
 *
 * <ul>
 *   <li>Change control (CC-*): write scopes, immutable released migrations,
 *       build/dependency changes, change-size limit, test protection, and a
 *       dependency allowlist (CC-006) for new and changed build files.</li>
 *   <li>Security (SEC-*): secrets, SQL built by concatenation, insecure
 *       randomness, process execution / deserialization.</li>
 *   <li>Compliance (CMP-*): no persisted or logged personal data (raw IP,
 *       user agent, e-mail, full referrer).</li>
 * </ul>
 */
@Component
public class PolicyEngine {

    private static final String MIGRATIONS = "src/main/resources/db/migration/";
    private static final Pattern TEST_ANNOTATION = Pattern.compile("@(Test|ParameterizedTest)\\b");
    private static final java.util.Set<String> GUARDRAIL_RULES = java.util.Set.of("SEC-001", "CMP-001", "CMP-002");

    private static final List<ContentRule> CONTENT_RULES = List.of(
            new ContentRule("SEC-001", Severity.CRITICAL, "Hard-coded credential or private key", false,
                    Pattern.compile("AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY-----"
                            + "|(?i)(password|passwd|secret|token|api[_-]?key)\\s*[=:]\\s*\"(?!\\$\\{)(?!dev-only)[^\"\\s]{12,}\"")),
            // Concatenating a variable into SQL is an injection risk; concatenating a constant (an ALL_CAPS name
            // such as a column list, not a method call) is not, and flagging it only cost a live run a cycle.
            new ContentRule("SEC-002", Severity.BLOCK, "SQL assembled by string concatenation (injection risk); use bind parameters",
                    true, Pattern.compile("\"[^\"]*\\b(?i:select|insert|update|delete)\\b[^\"]*\"\\s*\\+\\s*"
                            + "(?![A-Z][A-Z0-9_]*\\b(?!\\s*\\())[A-Za-z_(]")),
            new ContentRule("SEC-003", Severity.BLOCK, "Predictable randomness (java.util.Random / Math.random); use SecureRandom",
                    true, Pattern.compile("new\\s+(java\\.util\\.)?Random\\s*\\(|Math\\.random\\s*\\(|ThreadLocalRandom")),
            new ContentRule("SEC-004", Severity.BLOCK, "Process execution or Java deserialization in service code", true,
                    Pattern.compile("Runtime\\.getRuntime\\(\\)\\.exec|new\\s+ProcessBuilder|ObjectInputStream")),
            new ContentRule("SEC-005", Severity.WARN, "Permanent (301) redirect defeats click analytics and link disabling",
                    true, Pattern.compile("MOVED_PERMANENTLY|PERMANENT_REDIRECT")),
            new ContentRule("CMP-001", Severity.BLOCK, "Schema stores personal data (raw IP, user agent, e-mail, phone, full referrer)",
                    false, Pattern.compile("(?i)\\b(ip|ip_addr|ip_address|client_ip|remote_addr|user_agent|email|e_mail"
                            + "|phone|phone_number|referrer_url|full_referrer|referer_url)\\s+(VARCHAR|TEXT|CHAR|CLOB|INET)")),
            new ContentRule("CMP-002", Severity.BLOCK, "Personal data (client IP) written to logs", true,
                    Pattern.compile("log\\.(info|warn|error|debug|trace)\\(.*getRemoteAddr")));

    /** Browser code (pages and scripts the service ships): XSS sinks, inline code, third-party content, leaked keys. */
    private static final List<ContentRule> WEB_RULES = List.of(
            new ContentRule("WEB-001", Severity.BLOCK, "HTML injection sink (XSS); render values with textContent", false,
                    Pattern.compile("\\.(inner|outer)HTML\\s*\\+?=|insertAdjacentHTML\\s*\\(|document\\.write(ln)?\\s*\\(")),
            new ContentRule("WEB-002", Severity.BLOCK, "Code built from strings (eval, new Function, string timers)", false,
                    Pattern.compile("\\beval\\s*\\(|new\\s+Function\\s*\\(|set(Timeout|Interval)\\s*\\(\\s*[\"'`]")),
            new ContentRule("WEB-003", Severity.BLOCK, "Inline script or event handler; the Content-Security-Policy forbids them", false,
                    Pattern.compile("(?i)<script(?![^>]*\\bsrc\\s*=)[^>]*>|\\son(click|load|submit|input|change|error|mouse\\w*|key\\w*|focus|blur)\\s*=")),
            new ContentRule("WEB-004", Severity.BLOCK, "Third-party script, style or font; ship every asset in the jar", false,
                    Pattern.compile("(?i)<(script|link)\\b[^>]*\\b(src|href)\\s*=\\s*[\"']?(https?:)?//")),
            new ContentRule("WEB-005", Severity.BLOCK, "API key or secret kept in persistent browser storage; use sessionStorage", false,
                    Pattern.compile("localStorage\\.setItem|document\\.cookie\\s*=")));

    private static final Pattern DEPENDENCY = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL);
    private static final Pattern GROUP_ID = Pattern.compile("<groupId>\\s*([^<\\s]+)\\s*</groupId>");
    private static final Pattern ARTIFACT_ID = Pattern.compile("<artifactId>\\s*([^<\\s]+)\\s*</artifactId>");

    /** {@code groupId:artifactId} or {@code groupId:*}; empty disables CC-006. */
    private final List<String> allowedDependencies;

    /** No dependency allowlist (every other rule applies). */
    public PolicyEngine() {
        this(List.of());
    }

    public PolicyEngine(List<String> allowedDependencies) {
        this.allowedDependencies = allowedDependencies.stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /** Reads {@code orchestrator.policy.allowed-dependencies} (a YAML list, which {@code @Value} cannot bind). */
    @org.springframework.beans.factory.annotation.Autowired
    public PolicyEngine(org.springframework.core.env.Environment env) {
        this(org.springframework.boot.context.properties.bind.Binder.get(env)
                .bind("orchestrator.policy.allowed-dependencies",
                        org.springframework.boot.context.properties.bind.Bindable.listOf(String.class))
                .orElse(List.of()));
    }

    /** Guardrails for a proposed ChangeSet from {@code agent}. */
    public List<Finding> evaluate(String agent, ChangeSet changes, List<String> writeScope, int maxChangedLines) {
        List<Finding> findings = new ArrayList<>();
        List<PathMatcher> scope = writeScope.stream()
                .map(g -> FileSystems.getDefault().getPathMatcher("glob:" + g)).toList();
        int changedLines = 0;
        for (ChangeSet.FileChange c : changes.changes()) {
            String path = c.path();
            if (path.contains("..") || path.startsWith("/") || path.contains(":")) {
                findings.add(new Finding("CC-001", Severity.CRITICAL, path, 0, "Path traversal attempt"));
                continue;
            }
            if (scope.stream().noneMatch(m -> m.matches(Path.of(path)))) {
                findings.add(new Finding("CC-001", Severity.BLOCK, path, 0,
                        "Outside the write scope of agent '" + agent + "' " + writeScope));
            }
            if (path.startsWith(MIGRATIONS)) {
                if (c.before() != null) {
                    findings.add(new Finding("CC-002", Severity.BLOCK, path, 0,
                            "Released migrations are immutable; add a new V<n>__ migration instead"));
                } else {
                    findings.add(new Finding("CC-002", Severity.APPROVAL, path, 0,
                            "New schema migration: requires DBA/owner approval"));
                }
            }
            if (path.equals("pom.xml") && c.before() != null) {
                findings.add(new Finding("CC-003", Severity.APPROVAL, path, 0, "Build or dependency change"));
            }
            if (path.endsWith("pom.xml") && c.after() != null) {
                checkDependencies(c, findings);
            }
            if (path.startsWith("src/test/")) {
                checkTestProtection(c, findings);
                checkTestReadsGeneratedDocs(c, findings);
            }
            changedLines += countChangedLines(c);
            if (c.after() != null) {
                // Write-time guardrails: only what must never reach the workspace at all.
                // Code-level weaknesses are the security-review stage's job (full-tree scan).
                findings.addAll(scanContent(path, addedLines(c)).stream()
                        .filter(f -> GUARDRAIL_RULES.contains(f.rule())).toList());
            }
        }
        if (changedLines > maxChangedLines) {
            findings.add(new Finding("CC-004", Severity.APPROVAL, null, 0,
                    "Change touches " + changedLines + " lines (limit " + maxChangedLines + ")"));
        }
        return findings;
    }

    /** Full-tree scan used by the security reviewer (pre-existing issues count too). */
    public List<Finding> scanTree(Map<String, String> tree) {
        List<Finding> findings = new ArrayList<>();
        tree.forEach((path, content) -> {
            List<NumberedLine> lines = new ArrayList<>();
            String[] split = content.split("\n", -1);
            for (int i = 0; i < split.length; i++) {
                lines.add(new NumberedLine(i + 1, split[i]));
            }
            findings.addAll(scanContent(path, lines));
        });
        return findings;
    }

    private List<Finding> scanContent(String path, List<NumberedLine> lines) {
        List<Finding> findings = new ArrayList<>();
        boolean mainCode = path.startsWith("src/main/java/");
        if (path.startsWith("src/main/") && (path.endsWith(".html") || path.endsWith(".js") || path.endsWith(".mjs"))) {
            for (NumberedLine line : lines) {
                String text = line.text().strip();
                if (text.startsWith("//") || text.startsWith("*") || text.startsWith("/*") || text.startsWith("<!--")) {
                    continue;
                }
                for (ContentRule rule : WEB_RULES) {
                    if (rule.pattern().matcher(line.text()).find()) {
                        findings.add(new Finding(rule.id(), rule.severity(), path, line.number(), rule.message()));
                    }
                }
            }
            return findings;
        }
        boolean scannable = path.endsWith(".java") || path.endsWith(".sql") || path.endsWith(".yml")
                || path.endsWith(".yaml") || path.endsWith(".properties") || path.endsWith(".xml");
        if (!scannable) {
            return findings;
        }
        for (NumberedLine line : lines) {
            String text = line.text().strip();
            if (text.startsWith("//") || text.startsWith("*") || text.startsWith("--")
                    || (text.startsWith("#") && !path.endsWith(".java"))) {
                continue; // Java, SQL and YAML/properties comments
            }
            for (ContentRule rule : CONTENT_RULES) {
                if (rule.mainCodeOnly() && !mainCode) {
                    continue;
                }
                if (rule.id().startsWith("CMP-001") && !path.endsWith(".sql")) {
                    continue;
                }
                Matcher m = rule.pattern().matcher(line.text());
                if (m.find()) {
                    findings.add(new Finding(rule.id(), rule.severity(), path, line.number(), rule.message()));
                }
            }
        }
        return findings;
    }

    /**
     * TST-001: a test must not read docs/. The tech writer generates those files after the tests run, so such a
     * test fails, or passes only by timing, and sending the work back to the implementer cannot fix it.
     */
    private static void checkTestReadsGeneratedDocs(ChangeSet.FileChange c, List<Finding> findings) {
        if (c.after() == null) {
            return;
        }
        String[] lines = c.after().split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String text = lines[i].strip();
            if (text.startsWith("//") || text.startsWith("*") || text.startsWith("/*")) {
                continue;
            }
            if (READS_DOCS.matcher(lines[i]).find()) {
                findings.add(new Finding("TST-001", Severity.BLOCK, c.path(), i + 1,
                        "Test reads docs/, which is generated after the tests run; test the sources the generator "
                                + "reads (the @ConfigurationProperties record, application.yml, OpenAPI descriptions) "
                                + "or README.md instead"));
                return;
            }
        }
    }

    private static final Pattern READS_DOCS = Pattern.compile("\"(\\./)?docs/|\"(\\./)?docs\"\\s*[,)]");

    /** CC-006: each dependency a build file adds must be on the allowlist, or a human approves it. */
    private void checkDependencies(ChangeSet.FileChange c, List<Finding> findings) {
        if (allowedDependencies.isEmpty()) {
            return;
        }
        java.util.Set<String> existing = c.before() == null ? java.util.Set.of() : dependencies(c.before());
        for (String dep : dependencies(c.after())) {
            if (!existing.contains(dep) && !allowed(dep)) {
                findings.add(new Finding("CC-006", Severity.APPROVAL, c.path(), 0,
                        "Dependency not on the allowlist: " + dep));
            }
        }
    }

    /**
     * Every dependency in a POM that is not on the allowlist (pre-existing ones included): the security
     * review's SEC-012. Empty when no allowlist is configured.
     */
    public List<String> unapprovedDependencies(String pom) {
        if (allowedDependencies.isEmpty()) {
            return List.of();
        }
        return dependencies(pom).stream().filter(d -> !allowed(d)).toList();
    }

    private boolean allowed(String dep) {
        String group = dep.substring(0, dep.indexOf(':'));
        return allowedDependencies.stream().anyMatch(a -> a.equals(dep) || a.equals(group + ":*"));
    }

    /** {@code groupId:artifactId} of every {@code <dependency>} in a POM. */
    static java.util.Set<String> dependencies(String pom) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        Matcher dep = DEPENDENCY.matcher(pom);
        while (dep.find()) {
            Matcher g = GROUP_ID.matcher(dep.group(1));
            Matcher a = ARTIFACT_ID.matcher(dep.group(1));
            if (g.find() && a.find()) {
                out.add(g.group(1) + ":" + a.group(1));
            }
        }
        return out;
    }

    private static void checkTestProtection(ChangeSet.FileChange c, List<Finding> findings) {
        if (c.isDelete()) {
            findings.add(new Finding("CC-005", Severity.APPROVAL, c.path(), 0, "Agent deletes a test file"));
            return;
        }
        if (c.after().contains("@Disabled")) {
            findings.add(new Finding("CC-005", Severity.BLOCK, c.path(), 0, "Agents may not disable tests"));
        }
        if (c.before() != null && count(TEST_ANNOTATION, c.after()) < count(TEST_ANNOTATION, c.before())) {
            findings.add(new Finding("CC-005", Severity.APPROVAL, c.path(), 0, "Agent removes existing test cases"));
        }
    }

    private static int count(Pattern p, String text) {
        Matcher m = p.matcher(text);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    private static int countChangedLines(ChangeSet.FileChange c) {
        List<String> before = c.before() == null ? List.of() : c.before().lines().toList();
        List<String> after = c.after() == null ? List.of() : c.after().lines().toList();
        var patch = com.github.difflib.DiffUtils.diff(before, after);
        return patch.getDeltas().stream()
                .mapToInt(d -> Math.max(d.getSource().size(), d.getTarget().size())).sum();
    }

    /** Only lines the change adds are scanned, so a ChangeSet is judged on what it introduces. */
    private static List<NumberedLine> addedLines(ChangeSet.FileChange c) {
        List<String> after = c.after().lines().toList();
        List<NumberedLine> out = new ArrayList<>();
        if (c.before() == null) {
            for (int i = 0; i < after.size(); i++) {
                out.add(new NumberedLine(i + 1, after.get(i)));
            }
            return out;
        }
        var patch = com.github.difflib.DiffUtils.diff(c.before().lines().toList(), after);
        for (var delta : patch.getDeltas()) {
            int start = delta.getTarget().getPosition();
            List<String> lines = delta.getTarget().getLines();
            for (int i = 0; i < lines.size(); i++) {
                out.add(new NumberedLine(start + i + 1, lines.get(i)));
            }
        }
        return out;
    }

    private record ContentRule(String id, Severity severity, String message, boolean mainCodeOnly, Pattern pattern) {
    }

    private record NumberedLine(int number, String text) {
    }
}
