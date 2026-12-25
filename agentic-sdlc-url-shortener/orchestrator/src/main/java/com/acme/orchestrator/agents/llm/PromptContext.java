package com.acme.orchestrator.agents.llm;

import java.util.List;
import java.util.Map;

import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.support.Json;

/**
 * Builds the run-specific (user) part of live-agent prompts. System prompts and the product's
 * conventions are Markdown files: see {@link PromptLibrary}.
 */
final class PromptContext {

    private PromptContext() {
    }

    static String artifact(AgentContext ctx, String key) {
        return ctx.artifact(key).map(Json::canonical).orElse("(none)");
    }

    /** The source tree as tagged files. The model rewrites whole files, so it needs them verbatim. */
    static String sources(Map<String, String> files, List<String> excludePrefixes) {
        if (files.isEmpty()) {
            return "(empty: this is a new project)";
        }
        StringBuilder sb = new StringBuilder();
        files.forEach((path, content) -> {
            if (excludePrefixes.stream().noneMatch(path::startsWith)) {
                sb.append("<file path=\"").append(path).append("\">\n").append(content).append("\n</file>\n");
            }
        });
        return sb.toString();
    }

    static String feedback(AgentContext ctx) {
        List<String> fb = ctx.feedback().stream()
                .filter(f -> !f.startsWith(AgentContext.AMENDMENT_PREFIX)).toList();
        return fb.isEmpty() ? "(first attempt)"
                : "Earlier attempts FAILED. Fix every item below:\n- " + String.join("\n- ", fb);
    }
}
