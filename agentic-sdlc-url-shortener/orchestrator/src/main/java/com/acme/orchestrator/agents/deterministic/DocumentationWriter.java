package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Generates reference documentation from the code itself so it cannot drift:
 * the endpoint table from the controllers' mapping annotations and Javadoc,
 * the error catalogue from the domain exceptions, the configuration table
 * from application.yml, plus a changelog entry from the spec. Its write
 * scope is {@code docs/**} only.
 */
@Component
public class DocumentationWriter implements Agent {

    private static final Pattern CLASS_MAPPING = Pattern.compile("@RequestMapping\\(\\s*\"([^\"]*)\"");
    private static final Pattern METHOD_MAPPING = Pattern.compile("@(Get|Post|Put|Delete|Patch)Mapping(\\(\\s*\"([^\"]*)\"\\s*\\))?");
    private static final Pattern METHOD_NAME = Pattern.compile("\\s(\\w+)\\(");
    private static final Pattern ERROR = Pattern.compile("HttpStatus\\.(\\w+),\\s*\"(\\w+)\"");

    @Override
    public String name() {
        return "tech-writer";
    }

    @Override
    public AgentResult execute(AgentContext ctx) {
        Map<String, String> tree = new java.util.TreeMap<>(ctx.files());
        List<ChangeSet.FileChange> changes = new ArrayList<>();
        String version = version(tree.getOrDefault("pom.xml", ""));
        add(changes, tree, "docs/API.md", apiReference(tree, version));
        add(changes, tree, "docs/CONFIGURATION.md", ConfigurationReference.markdown(tree));
        add(changes, tree, "docs/CHANGELOG.md", changelog(tree.get("docs/CHANGELOG.md"), version, ctx));
        return new AgentResult().changes(new ChangeSet(changes))
                .artifact("docs", Json.object().put("version", version)
                        .set("files", Json.valueToTree(changes.stream().map(ChangeSet.FileChange::path).toList())))
                .summary(changes.size() + " documentation file(s) generated from source for v" + version);
    }

    private static void add(List<ChangeSet.FileChange> changes, Map<String, String> tree, String path, String content) {
        String before = tree.get(path);
        if (!content.equals(before)) {
            changes.add(new ChangeSet.FileChange(path, before, content));
        }
    }

    static String version(String pom) {
        int parentEnd = pom.indexOf("</parent>");
        Matcher m = Pattern.compile("<version>([^<]+)</version>").matcher(pom);
        return m.find(Math.max(0, parentEnd)) ? m.group(1) : "0.0.0";
    }

    private static String apiReference(Map<String, String> tree, String version) {
        StringBuilder sb = new StringBuilder("# API reference (v" + version + ")\n\n")
                .append("_Generated from the controller source by the documentation agent. Do not edit by hand._\n\n")
                .append("| Method | Path | Handler | Description |\n|---|---|---|---|\n");
        tree.forEach((path, src) -> {
            if (!path.startsWith("src/main/java/") || !src.contains("@RestController")) {
                return;
            }
            Matcher cm = CLASS_MAPPING.matcher(src);
            String prefix = cm.find() ? cm.group(1) : "";
            String cls = path.substring(path.lastIndexOf('/') + 1).replace(".java", "");
            String[] lines = src.split("\n");
            String javadoc = "";
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].strip();
                if (line.startsWith("/**")) {
                    StringBuilder doc = new StringBuilder();
                    for (; i < lines.length && !lines[i].contains("*/"); i++) {
                        doc.append(lines[i].strip().replaceFirst("^/?\\*+\\s?", "")).append(' ');
                    }
                    doc.append(lines[Math.min(i, lines.length - 1)].replace("*/", "").strip().replaceFirst("^/?\\*+\\s?", ""));
                    javadoc = doc.toString().replaceAll("\\s+", " ").replaceAll("\\{@\\w+ ([^}]*)}", "$1").strip();
                    int dot = javadoc.indexOf(". ");
                    javadoc = dot > 0 ? javadoc.substring(0, dot + 1) : javadoc;
                    continue;
                }
                Matcher mm = METHOD_MAPPING.matcher(line);
                if (mm.find() && !line.startsWith("@RequestMapping")) {
                    // "{code:[A-Za-z0-9_-]{3,32}}" -> "{code}": drop the regex, one variable per segment
                    String sub = mm.group(3) == null ? "" : mm.group(3).replaceAll("\\{(\\w+):[^/]*}", "{$1}");
                    String handler = "";
                    for (int j = i + 1; j < Math.min(lines.length, i + 4); j++) {
                        Matcher nm = METHOD_NAME.matcher(lines[j]);
                        if (lines[j].contains("public") && nm.find()) {
                            handler = cls + "." + nm.group(1);
                            break;
                        }
                    }
                    sb.append("| ").append(mm.group(1).toUpperCase()).append(" | `").append(prefix).append(sub)
                            .append("` | `").append(handler).append("` | ").append(javadoc.replace("|", "\\|")).append(" |\n");
                    javadoc = "";
                } else if (!line.startsWith("@") && !line.isEmpty()) {
                    javadoc = line.contains("class ") ? "" : javadoc;
                }
            }
        });
        sb.append("\n## Errors\n\nAll errors use one envelope: `{\"error\": {\"code\": \"...\", \"message\": \"...\"}}`.\n\n")
                .append("| HTTP status | Error code |\n|---|---|\n");
        tree.forEach((path, src) -> {
            if (path.startsWith("src/main/java/") && path.contains("/error/")) {
                Matcher em = ERROR.matcher(src);
                while (em.find()) {
                    sb.append("| ").append(em.group(1)).append(" | `").append(em.group(2)).append("` |\n");
                }
            }
        });
        return sb.toString();
    }

    private static String changelog(String existing, String version, AgentContext ctx) {
        JsonNode spec = ctx.artifact("spec").orElseThrow();
        String header = "# Changelog\n\n";
        String body = existing == null ? "" : existing.replaceFirst("^# Changelog\\n\\n", "");
        String marker = "## " + version + " ";
        int start = body.indexOf(marker);
        if (start >= 0) { // regenerating the same version replaces its entry instead of duplicating it
            int end = body.indexOf("\n## ", start + 1);
            body = body.substring(0, start) + (end < 0 ? "" : body.substring(end + 1));
        }
        StringBuilder entry = new StringBuilder(marker + "(" + LocalDate.now() + ") - " + spec.path("title").asString() + "\n\n");
        for (JsonNode r : spec.path("requirements")) {
            entry.append("- ").append(r.path("id").asString()).append(": ").append(r.path("statement").asString()).append('\n');
        }
        return header + entry + "\n" + body;
    }
}
