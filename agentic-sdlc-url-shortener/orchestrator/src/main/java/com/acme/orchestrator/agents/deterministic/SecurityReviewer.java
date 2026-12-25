package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.acme.orchestrator.governance.PolicyEngine;
import com.acme.orchestrator.model.Finding;
import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

/**
 * Static security and compliance review of the whole workspace (pre-existing
 * code included, unlike the per-change guardrails), plus structural checks
 * a pattern scan cannot express: request bodies must be validated, the
 * management API must require authentication, and dependencies must be on
 * the organisation's allowlist (the same list policy CC-006 applies).
 */
@Component
public class SecurityReviewer implements Agent {

    private static final Pattern REQUEST_BODY = Pattern.compile("(@Valid\\s+)?@RequestBody");
    /** A controller mapping under /api/, on the class or on a method. */
    static final Pattern MANAGEMENT_MAPPING = Pattern.compile(
            "@(Request|Get|Post|Put|Patch|Delete)Mapping\\(\\s*(?:(?:value|path)\\s*=\\s*)?\\{?\\s*\"/api/");
    /** Lightweight design: an interceptor registered for the whole management API. */
    private static final Pattern API_INTERCEPTOR = Pattern.compile("addPathPatterns\\(\\s*\"/api/\\*\\*\"");
    /** Spring Security: /api/** (or every request) requires an authenticated caller or a role. */
    private static final Pattern API_SECURED = Pattern.compile(
            "(requestMatchers\\([^)]*\"/api/\\*\\*\"[^)]*\\)|anyRequest\\(\\))\\s*\\.\\s*"
                    + "(authenticated|hasRole|hasAnyRole|hasAuthority|hasAnyAuthority|access)\\(");
    private static final Pattern API_OPENED = Pattern.compile(
            "requestMatchers\\([^)]*\"/api/\\*\\*\"[^)]*\\)\\s*\\.\\s*permitAll\\(");

    private final PolicyEngine policy;

    public SecurityReviewer(PolicyEngine policy) {
        this.policy = policy;
    }

    @Override
    public String name() {
        return "security-reviewer";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        Map<String, String> tree = new java.util.TreeMap<>(ctx.files());
        List<Finding> findings = new ArrayList<>(policy.scanTree(tree));

        tree.forEach((path, src) -> {
            if (!path.startsWith("src/main/java/") || !src.contains("@RestController")) {
                return;
            }
            Matcher m = REQUEST_BODY.matcher(src);
            while (m.find()) {
                if (m.group(1) == null) {
                    findings.add(new Finding("SEC-010", Finding.Severity.BLOCK, path, lineOf(src, m.start()),
                            "@RequestBody without @Valid: input is not validated"));
                }
            }
        });
        if (!managementApiProtected(tree)) {
            findings.add(new Finding("SEC-011", Finding.Severity.BLOCK, null, 0,
                    "Management API (/api/**) does not require authentication: register the API-key interceptor "
                            + "for /api/**, or require authentication for it in the SecurityFilterChain"));
        }
        String pom = tree.get("pom.xml");
        if (pom != null) {
            for (String dep : policy.unapprovedDependencies(pom)) {
                findings.add(new Finding("SEC-012", Finding.Severity.APPROVAL, "pom.xml", 0,
                        "Dependency '" + dep + "' is not on the allowlist"));
            }
        }

        List<Finding> blocking = findings.stream()
                .filter(f -> f.severity() == Finding.Severity.BLOCK || f.severity() == Finding.Severity.CRITICAL).toList();
        ObjectNode report = Json.object();
        report.put("filesScanned", tree.size());
        report.put("blocking", blocking.size());
        report.set("blockingFindings", Json.valueToTree(blocking.stream().map(Finding::toString).toList()));
        report.set("findings", Json.valueToTree(findings.stream().map(Finding::toString).toList()));
        AgentResult result = new AgentResult().artifact("securityReport", report);
        findings.stream().filter(f -> f.severity() == Finding.Severity.APPROVAL).forEach(result::finding);
        return result.summary(tree.size() + " file(s) scanned; " + findings.size() + " finding(s), " + blocking.size()
                + " blocking");
    }

    /**
     * True when there is no management API, or it is protected by either design the conventions allow: an
     * interceptor on /api/**, or a Spring Security filter chain that requires authentication for /api/**
     * (or for every request) and does not open /api/** with permitAll.
     */
    static boolean managementApiProtected(Map<String, String> tree) {
        Map<String, String> main = new java.util.TreeMap<>();
        tree.forEach((path, src) -> {
            if (path.startsWith("src/main/java/")) {
                main.put(path, src);
            }
        });
        if (main.values().stream().noneMatch(s -> MANAGEMENT_MAPPING.matcher(s).find())) {
            return true;
        }
        if (main.values().stream().anyMatch(s -> API_INTERCEPTOR.matcher(s).find())) {
            return true;
        }
        return main.values().stream().anyMatch(s -> s.contains("SecurityFilterChain") && API_SECURED.matcher(s).find())
                && main.values().stream().noneMatch(s -> API_OPENED.matcher(s).find());
    }

    private static int lineOf(String src, int offset) {
        return (int) src.substring(0, offset).chars().filter(c -> c == '\n').count() + 1;
    }
}
