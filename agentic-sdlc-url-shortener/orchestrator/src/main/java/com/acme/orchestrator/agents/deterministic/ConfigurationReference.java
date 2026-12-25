package com.acme.orchestrator.agents.deterministic;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.acme.orchestrator.support.Json;
import tools.jackson.databind.JsonNode;

/**
 * The service's configuration reference, generated from the code so it cannot drift. The source of truth is the
 * {@code @ConfigurationProperties} record: every property, nested records included, with its type, its default
 * ({@code @DefaultValue}) and whether it is required ({@code @NotBlank}/{@code @NotNull} with no default).
 * {@code application.yml} values override the record's defaults, as they do at run time. Secrets are required
 * and have no default by design, so they appear here even though {@code application.yml} never names them.
 */
final class ConfigurationReference {

    private ConfigurationReference() {
    }

    record Property(String name, String type, String defaultValue, boolean required, String constraints) {

        String environmentVariable() {
            return name.replaceAll("[.-]", "_").toUpperCase(Locale.ROOT);
        }
    }

    private static final Pattern PROPERTIES = Pattern.compile("@ConfigurationProperties\\(\\s*(?:prefix\\s*=\\s*)?\"([^\"]+)\"\\s*\\)");

    static String markdown(Map<String, String> tree) {
        StringBuilder sb = new StringBuilder("# Configuration\n\n_Generated from the code: the `@ConfigurationProperties` "
                + "record(s) and `src/main/resources/application.yml`._ Spring Boot binds each property from the "
                + "environment variable shown, which overrides `application.yml`.\n\n");
        List<Property> properties = properties(tree);
        if (properties.isEmpty()) {
            return sb.append("No `@ConfigurationProperties` record found.\n").toString();
        }
        List<Property> required = properties.stream().filter(Property::required).toList();
        if (!required.isEmpty()) {
            sb.append("## Required\n\nThe service refuses to start without these. They have no default on purpose: "
                    + "set them in the environment (secrets come from the platform's secret store, never from a file "
                    + "in the repository).\n\n| Property | Environment variable | Type | Constraint |\n|---|---|---|---|\n");
            required.forEach(p -> sb.append("| `").append(p.name()).append("` | `").append(p.environmentVariable())
                    .append("` | ").append(p.type()).append(" | ").append(p.constraints()).append(" |\n"));
            sb.append('\n');
        }
        sb.append("## Optional\n\n| Property | Environment variable | Type | Default |\n|---|---|---|---|\n");
        properties.stream().filter(p -> !p.required()).forEach(p -> sb.append("| `").append(p.name()).append("` | `")
                .append(p.environmentVariable()).append("` | ").append(p.type()).append(" | ")
                .append(p.defaultValue() == null ? "none" : "`" + p.defaultValue() + "`").append(" |\n"));
        List<Map.Entry<String, String>> other = otherSettings(tree);
        if (!other.isEmpty()) {
            sb.append("\n## Other settings\n\nSet in `application.yml` for Spring Boot and the libraries the service uses. "
                    + "A value written `${VARIABLE:default}` reads that environment variable.\n\n"
                    + "| Property | Environment variable | Value |\n|---|---|---|\n");
            for (Map.Entry<String, String> e : other) {
                Matcher placeholder = PLACEHOLDER.matcher(e.getValue());
                // A bracketed map key ([http.server.requests]) has no environment-variable form.
                String env = placeholder.matches() ? placeholder.group(1)
                        : e.getKey().matches(".*\\[[^\\d\\]][^\\]]*].*") ? null
                        : e.getKey().replaceAll("[.-]", "_").replaceAll("\\[\\d+]", "").toUpperCase(Locale.ROOT);
                String value = placeholder.matches() ? (placeholder.group(2) == null ? "none" : placeholder.group(2)) : e.getValue();
                sb.append("| `").append(e.getKey()).append("` | ").append(env == null ? "—" : "`" + env + "`").append(" | ")
                        .append(value.isEmpty() ? "empty" : "`" + value.replace("|", "\\|") + "`").append(" |\n");
            }
        }
        return sb.toString();
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Z0-9_]+)(?::([^}]*))?}");

    /**
     * Every value in {@code application.yml} outside the {@code @ConfigurationProperties} prefixes, flattened to
     * dotted names: Spring Boot's own settings ({@code server.*}, {@code spring.*}, {@code management.*}) that an
     * operator may still need to change.
     */
    static List<Map.Entry<String, String>> otherSettings(Map<String, String> tree) {
        List<String> prefixes = new ArrayList<>();
        tree.forEach((path, source) -> {
            if (path.startsWith("src/main/java/") && path.endsWith(".java")) {
                Matcher m = PROPERTIES.matcher(source);
                while (m.find()) {
                    prefixes.add(m.group(1));
                }
            }
        });
        List<Map.Entry<String, String>> out = new ArrayList<>();
        flatten("", yaml(tree.getOrDefault("src/main/resources/application.yml", "")), out);
        return out.stream().filter(e -> prefixes.stream().noneMatch(p -> e.getKey().equals(p) || e.getKey().startsWith(p + ".")))
                .toList();
    }

    private static void flatten(String name, JsonNode node, List<Map.Entry<String, String>> out) {
        if (node.isObject()) {
            node.properties().forEach(e -> flatten(name.isEmpty() ? e.getKey() : name + "." + e.getKey(), e.getValue(), out));
        } else if (node.isArray()) {
            if (node.valueStream().allMatch(JsonNode::isValueNode)) {
                out.add(Map.entry(name, String.join(",", node.valueStream().map(JsonNode::asString).toList())));
            } else {
                int i = 0;
                for (JsonNode item : node) {
                    flatten(name + "[" + i++ + "]", item, out);
                }
            }
        } else if (!name.isEmpty() && !node.isNull() && !node.isMissingNode()) {
            out.add(Map.entry(name, node.asString()));
        }
    }

    static List<Property> properties(Map<String, String> tree) {
        List<Property> out = new ArrayList<>();
        JsonNode yml = yaml(tree.getOrDefault("src/main/resources/application.yml", ""));
        tree.forEach((path, source) -> {
            if (!path.startsWith("src/main/java/") || !path.endsWith(".java")) {
                return;
            }
            Matcher m = PROPERTIES.matcher(source);
            if (!m.find()) {
                return;
            }
            String prefix = m.group(1);
            Map<String, String> records = records(source);
            String root = records.entrySet().stream().filter(e -> source.indexOf("record " + e.getKey() + "(") > m.start())
                    .map(Map.Entry::getKey).findFirst().orElse(null);
            if (root != null) {
                collect(prefix, records.get(root), records, yml, out);
            }
        });
        return out;
    }

    private static void collect(String prefix, String components, Map<String, String> records, JsonNode yml,
                                List<Property> out) {
        for (String component : split(components)) {
            Matcher c = Pattern.compile("((?:@[\\w.]+(?:\\((?:[^()]|\\([^()]*\\))*\\))?\\s*)*)([\\w.<>, ?]+?)\\s+(\\w+)\\s*$",
                    Pattern.DOTALL).matcher(component.strip());
            if (!c.find()) {
                continue;
            }
            String annotations = c.group(1);
            String type = c.group(2).replaceAll("\\s+", "");
            String name = prefix + "." + kebab(c.group(3));
            String simpleType = type.contains(".") ? type.substring(type.lastIndexOf('.') + 1) : type;
            if (records.containsKey(simpleType)) {
                collect(name, records.get(simpleType), records, yml, out);
                continue;
            }
            Matcher d = Pattern.compile("@DefaultValue\\(\\s*(\\{[^}]*}|\"[^\"]*\")\\s*\\)").matcher(annotations);
            String declared = d.find() ? d.group(1).replaceAll("[{}\"]", "").replaceAll("\\s*,\\s*", ",").strip() : null;
            JsonNode configured = yml.at("/" + name.replace('.', '/'));
            String value = configured.isMissingNode() || configured.isNull() ? declared
                    : configured.isArray() ? String.join(",", configured.valueStream().map(JsonNode::asString).toList())
                    : configured.asString();
            boolean notNull = annotations.contains("@NotBlank") || annotations.contains("@NotNull");
            List<String> constraints = new ArrayList<>();
            if (annotations.contains("@NotBlank")) {
                constraints.add("not blank");
            }
            if (annotations.contains("@Positive")) {
                constraints.add("positive");
            }
            out.add(new Property(name, simpleType, value, notNull && value == null,
                    constraints.isEmpty() ? "set" : String.join(", ", constraints)));
        }
    }

    /** Record name to the text of its component list, for every record declared in the file. */
    static Map<String, String> records(String source) {
        Map<String, String> out = new LinkedHashMap<>();
        Matcher m = Pattern.compile("\\brecord\\s+(\\w+)\\s*\\(").matcher(source);
        while (m.find()) {
            int depth = 1;
            int i = m.end();
            while (i < source.length() && depth > 0) {
                char ch = source.charAt(i++);
                if (ch == '(') {
                    depth++;
                } else if (ch == ')') {
                    depth--;
                }
            }
            out.put(m.group(1), source.substring(m.end(), Math.max(m.end(), i - 1)));
        }
        return out;
    }

    /** Splits a component list at the commas between components (not inside annotations or generics). */
    static List<String> split(String components) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        String text = components.replaceAll("(?m)//.*$", "").replaceAll("(?s)/\\*.*?\\*/", "");
        for (char ch : text.toCharArray()) {
            if (ch == '(' || ch == '{' || ch == '<') {
                depth++;
            } else if (ch == ')' || ch == '}' || ch == '>') {
                depth--;
            }
            if (ch == ',' && depth == 0) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        if (!current.toString().isBlank()) {
            parts.add(current.toString());
        }
        return parts;
    }

    static String kebab(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);
    }

    private static JsonNode yaml(String text) {
        if (text.isBlank()) {
            return Json.object();
        }
        try {
            JsonNode n = Json.YAML.readTree(text);
            return n == null ? Json.object() : n;
        } catch (RuntimeException e) {
            return Json.object(); // multi-document or invalid YAML: fall back to the record's defaults
        }
    }
}
