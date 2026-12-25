package com.acme.orchestrator.agents.llm;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.acme.orchestrator.model.ScenarioSpec;
import com.acme.orchestrator.support.Json;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The live agents' system prompts, kept as Markdown files rather than Java strings so they can be
 * reviewed as text and changed without recompiling.
 *
 * <ul>
 *   <li>Role prompts (how each agent behaves) belong to the orchestrator: {@code prompts/<role>.md} on the
 *       classpath, or in the directory {@code orchestrator.prompts.dir} when set. All are loaded at
 *       startup, so a missing or empty prompt stops the orchestrator before any run starts.</li>
 *   <li>Conventions (the product's engineering rules) belong to the project: the file a scenario names
 *       in {@code conventions:}, read when the agent runs.</li>
 * </ul>
 *
 * <p>Every composed prompt carries the SHA-256 of each part. The coordinator writes those hashes to the
 * audit log with the agent's output, so each artifact can be traced to the exact prompt text behind it.
 */
@Component
public class PromptLibrary {

    public static final List<String> ROLES = List.of("requirements-analyst", "architect", "planner", "implementer");

    private final Map<String, Prompt> roles = new LinkedHashMap<>();

    public PromptLibrary(@Value("${orchestrator.prompts.dir:}") String dir) {
        for (String role : ROLES) {
            String text = dir == null || dir.isBlank() ? classpath("prompts/" + role + ".md")
                    : file(Path.of(dir, role + ".md"));
            if (text.isBlank()) {
                throw new IllegalStateException("Prompt for role '" + role + "' is empty");
            }
            roles.put(role, new Prompt("prompt:" + role, text.strip(), Json.sha256(text.strip())));
        }
    }

    /** The prompts packaged with the orchestrator. */
    public static PromptLibrary packaged() {
        return new PromptLibrary("");
    }

    public Prompt role(String role) {
        Prompt p = roles.get(role);
        if (p == null) {
            throw new IllegalArgumentException("No prompt for role '" + role + "'");
        }
        return p;
    }

    /** The scenario's conventions file, if it names one. A named file that is missing fails the attempt. */
    public static Optional<Prompt> conventions(ScenarioSpec scenario) {
        Optional<Path> path = scenario.conventionsPath();
        if (path.isEmpty()) {
            return Optional.empty();
        }
        String text = file(path.get()).strip();
        return Optional.of(new Prompt("conventions:" + scenario.conventions(), text, Json.sha256(text)));
    }

    /** System prompt for a role: the role prompt, followed by the project conventions when requested. */
    public Composed compose(String role, ScenarioSpec scenario, boolean withConventions) {
        Prompt base = role(role);
        Map<String, String> provenance = new LinkedHashMap<>();
        provenance.put(base.name(), base.sha256());
        StringBuilder system = new StringBuilder(base.text());
        if (withConventions) {
            conventions(scenario).ifPresent(c -> {
                system.append("\n\n").append(c.text());
                provenance.put(c.name(), c.sha256());
            });
        }
        return new Composed(system.toString(), provenance);
    }

    private static String classpath(String resource) {
        try (InputStream in = PromptLibrary.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Missing prompt resource " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String file(Path path) {
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("Missing prompt file " + path);
        }
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** One prompt file: its name in the audit trail, its text and the SHA-256 of that text. */
    public record Prompt(String name, String text, String sha256) {
    }

    /** A system prompt and the hash of every file it was built from. */
    public record Composed(String system, Map<String, String> provenance) {
    }
}
