package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Brownfield codebase reasoning, computed from the actual source:
 * builds the class-level dependency graph of the workspace, finds the
 * classes the requirement touches (keyword seeds), propagates impact to
 * their dependents, and derives affected HTTP endpoints, tables,
 * migrations, tests and the request data flow.
 */
@Component
public class ImpactAnalyzer implements Agent {

    private static final Pattern PACKAGE = Pattern.compile("^package\\s+([\\w.]+);", Pattern.MULTILINE);
    private static final Pattern TYPE_DECL = Pattern.compile("\\b(class|record|interface|enum)\\s+(\\w+)");
    private static final Pattern MAPPING = Pattern.compile(
            "@(Get|Post|Put|Delete|Patch|Request)Mapping\\s*(\\(\\s*(value\\s*=\\s*)?\"([^\"]*)\")?");
    private static final Pattern TABLE = Pattern.compile("(?i)\\b(from|into|update|join|table)\\s+([a-z_][a-z0-9_]*)");

    @Override
    public String name() {
        return "impact-analyzer";
    }

    record JavaClass(String name, String path, String pkg, String layer, String source, Set<String> uses) {
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        Map<String, String> tree = new java.util.TreeMap<>(ctx.files());
        Map<String, JavaClass> classes = parse(tree);
        JsonNode spec = ctx.artifact("spec").orElseThrow();
        List<String> keywords = keywords(spec);

        // Seeds: production classes named after a requirement keyword, or whose body is about it
        // (3+ mentions; a passing mention is not impact). Tests are reported separately.
        Map<String, List<String>> seeds = new LinkedHashMap<>();
        for (JavaClass c : classes.values()) {
            if (c.layer().equals("test")) {
                continue;
            }
            String lowerName = c.name().toLowerCase(Locale.ROOT);
            String lowerSrc = c.source().toLowerCase(Locale.ROOT);
            for (String k : keywords) {
                if (lowerName.contains(k) || countOccurrences(lowerSrc, k) >= 3) {
                    seeds.computeIfAbsent(c.name(), x -> new ArrayList<>()).add(k);
                }
            }
        }
        // Propagate to dependents (who calls the changed code) up to two hops.
        Map<String, Set<String>> dependents = new HashMap<>();
        classes.values().forEach(c -> c.uses().forEach(u -> dependents.computeIfAbsent(u, k -> new TreeSet<>()).add(c.name())));
        Map<String, String> impacted = new LinkedHashMap<>();
        seeds.keySet().forEach(s -> impacted.put(s, "seed"));
        List<String> frontier = new ArrayList<>(seeds.keySet());
        for (int hop = 1; hop <= 2; hop++) {
            List<String> next = new ArrayList<>();
            for (String c : frontier) {
                for (String d : dependents.getOrDefault(c, Set.of())) {
                    if (!impacted.containsKey(d) && !classes.get(d).path().startsWith("src/test/")) {
                        impacted.put(d, "depends on " + c);
                        next.add(d);
                    }
                }
            }
            frontier = next;
        }

        ArrayNode impactedNodes = Json.array();
        Set<String> layers = new TreeSet<>();
        Set<String> endpoints = new TreeSet<>();
        Set<String> tables = new TreeSet<>();
        impacted.forEach((name, why) -> {
            JavaClass c = classes.get(name);
            layers.add(c.layer());
            impactedNodes.add(Json.object().put("class", name).put("layer", c.layer()).put("path", c.path())
                    .put("reason", why).set("matchedKeywords", Json.valueToTree(seeds.getOrDefault(name, List.of()))));
            if (c.layer().equals("web")) {
                endpoints.addAll(endpoints(c.source()));
            }
            if (c.layer().equals("repository")) {
                Matcher m = TABLE.matcher(c.source());
                while (m.find()) {
                    tables.add(m.group(2).toLowerCase(Locale.ROOT));
                }
            }
        });
        tables.retainAll(declaredTables(tree));
        List<String> tests = classes.values().stream().filter(c -> c.path().startsWith("src/test/"))
                .filter(c -> c.uses().stream().anyMatch(impacted::containsKey)
                        || endpoints.stream().anyMatch(e -> c.source().contains(e.replaceAll(".* ", "").replaceAll("\\{.*", ""))))
                .map(JavaClass::name).sorted().toList();
        List<String> migrations = tree.keySet().stream().filter(p -> p.startsWith("src/main/resources/db/migration/")).toList();

        String risk = layers.contains("repository") || !endpoints.isEmpty() ? "HIGH" : layers.size() > 1 ? "MEDIUM" : "LOW";
        ObjectNode impact = Json.object();
        impact.set("keywords", Json.valueToTree(keywords));
        impact.put("classesScanned", classes.size());
        impact.set("seeds", Json.valueToTree(seeds));
        impact.set("impacted", impactedNodes);
        impact.set("layers", Json.valueToTree(layers));
        impact.set("endpoints", Json.valueToTree(endpoints));
        impact.set("tables", Json.valueToTree(tables));
        impact.set("existingMigrations", Json.valueToTree(migrations));
        impact.set("testsToRerun", Json.valueToTree(tests));
        impact.set("dataFlow", Json.valueToTree(dataFlow(classes, impacted.keySet())));
        impact.put("risk", risk);
        impact.put("rationale", "risk " + risk + ": impact reaches layers " + layers
                + (tables.isEmpty() ? "" : " and tables " + tables) + (endpoints.isEmpty() ? "" : " and public endpoints"));
        return new AgentResult().artifact("impact", impact)
                .decision("Change risk classification", risk, impact.path("rationale").asString(), List.of("LOW", "MEDIUM", "HIGH"))
                .summary(impacted.size() + " impacted class(es) of " + classes.size() + " across " + layers
                        + "; " + tests.size() + " test class(es) to re-run");
    }

    static Map<String, JavaClass> parse(Map<String, String> tree) {
        Map<String, JavaClass> raw = new LinkedHashMap<>();
        tree.forEach((path, src) -> {
            if (!path.endsWith(".java")) {
                return;
            }
            Matcher pm = PACKAGE.matcher(src);
            String pkg = pm.find() ? pm.group(1) : "";
            Matcher tm = TYPE_DECL.matcher(src);
            if (!tm.find()) {
                return;
            }
            String name = path.substring(path.lastIndexOf('/') + 1, path.length() - 5);
            raw.put(name, new JavaClass(name, path, pkg, layer(pkg, path), src, new LinkedHashSet<>()));
        });
        for (JavaClass c : raw.values()) {
            String code = codeOnly(c.source()); // a class named in a message or comment is not a dependency
            for (String other : raw.keySet()) {
                if (!other.equals(c.name()) && Pattern.compile("\\b" + other + "\\b").matcher(code).find()) {
                    c.uses().add(other);
                }
            }
        }
        return raw;
    }

    /** Source with comments, text blocks and string/char literals removed. */
    static String codeOnly(String src) {
        return src.replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("//[^\n]*", " ")
                .replaceAll("(?s)\"\"\".*?\"\"\"", "\"\"")
                .replaceAll("\"(\\\\.|[^\"\\\\])*\"", "\"\"")
                .replaceAll("'(\\\\.|[^'\\\\])'", "''");
    }

    private static String layer(String pkg, String path) {
        if (path.startsWith("src/test/")) {
            return "test";
        }
        String last = pkg.substring(pkg.lastIndexOf('.') + 1);
        return switch (last) {
            case "web", "dto" -> "web";
            case "service" -> "service";
            case "repository" -> "repository";
            case "domain" -> "domain";
            case "config" -> "config";
            case "validation" -> "validation";
            case "error" -> "error";
            default -> "app";
        };
    }

    private static List<String> keywords(JsonNode spec) {
        Set<String> out = new LinkedHashSet<>();
        spec.path("keywords").forEach(k -> out.add(k.asString().toLowerCase(Locale.ROOT)));
        return List.copyOf(out);
    }

    private static int countOccurrences(String text, String word) {
        int n = 0;
        for (int i = text.indexOf(word); i >= 0; i = text.indexOf(word, i + word.length())) {
            n++;
        }
        return n;
    }

    private static List<String> endpoints(String src) {
        String prefix = "";
        Matcher rm = Pattern.compile("@RequestMapping\\(\\s*\"([^\"]*)\"").matcher(src);
        if (rm.find()) {
            prefix = rm.group(1);
        }
        List<String> out = new ArrayList<>();
        Matcher m = MAPPING.matcher(src);
        while (m.find()) {
            if (m.group(1).equals("Request")) {
                continue;
            }
            String sub = m.group(4) == null ? "" : m.group(4).replaceAll("\\{(\\w+):[^/]*}", "{$1}");
            out.add(m.group(1).toUpperCase(Locale.ROOT) + " " + prefix + sub);
        }
        return out;
    }

    private static Set<String> declaredTables(Map<String, String> tree) {
        Set<String> out = new TreeSet<>();
        Pattern create = Pattern.compile("(?i)create\\s+table\\s+([a-z_][a-z0-9_]*)");
        tree.forEach((p, s) -> {
            if (p.endsWith(".sql")) {
                Matcher m = create.matcher(s);
                while (m.find()) {
                    out.add(m.group(1).toLowerCase(Locale.ROOT));
                }
            }
        });
        return out;
    }

    /** Request paths through impacted code: controller -> service -> repository. */
    private static List<String> dataFlow(Map<String, JavaClass> classes, Set<String> impacted) {
        List<String> flows = new ArrayList<>();
        for (String name : impacted) {
            JavaClass c = classes.get(name);
            if (!c.layer().equals("web") || name.endsWith("Interceptor")) {
                continue;
            }
            for (String svc : c.uses()) {
                if (!classes.containsKey(svc) || !classes.get(svc).layer().equals("service")) {
                    continue;
                }
                List<String> repos = classes.get(svc).uses().stream()
                        .filter(u -> classes.containsKey(u) && classes.get(u).layer().equals("repository")).toList();
                flows.add(name + " -> " + svc + (repos.isEmpty() ? "" : " -> " + String.join(", ", repos)));
            }
        }
        return flows;
    }
}
