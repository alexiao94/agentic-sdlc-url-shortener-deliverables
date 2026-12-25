package com.acme.orchestrator.agents.deterministic;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.support.Json;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Offline implementation agent. Replays the reviewed change attempts in the
 * scenario's replay fixtures: attempt N of the stage uses entry N, so a scenario can
 * script a first attempt with a known defect (marked {@code faultInjection})
 * to show how retries, policy blocks, rollbacks and loop-backs behave.
 *
 * <p>Operations: {@code copyTree} (a directory of files), {@code write},
 * {@code replace} (exact text, must match exactly once) and {@code delete}.
 * The result is a ChangeSet against the current workspace; nothing is
 * written here.
 */
@Component
public class ReplayImplementer implements Agent {

    @Override
    public String name() {
        return "implementer";
    }

    @Override
    public AgentResult execute(AgentContext ctx) throws IOException {
        JsonNode attempts = ctx.replay("implement").path("attempts");
        if (!attempts.isArray() || attempts.isEmpty()) {
            throw new IllegalStateException("scenario has no replay fixtures for implementation");
        }
        JsonNode attempt = attempts.get(Math.min(ctx.execution(), attempts.size()) - 1);
        Path base = ctx.scenario().directory();
        Map<String, String> files = new LinkedHashMap<>(new java.util.TreeMap<>(ctx.files()));
        Map<String, String> original = Map.copyOf(files);

        for (JsonNode op : attempt.path("operations")) {
            String kind = op.path("op").asString();
            switch (kind) {
                case "copyTree" -> Workspace.tree(base.resolve(op.path("from").asString()))
                        .forEach(files::put);
                case "write" -> files.put(op.path("path").asString(), op.has("from")
                        ? Files.readString(base.resolve(op.path("from").asString())).replace("\r\n", "\n")
                        : op.path("content").asString());
                case "replace" -> {
                    String path = op.path("path").asString();
                    String content = files.get(path);
                    String find = op.path("find").asString();
                    if (content == null) {
                        throw new IllegalStateException("replace: no file " + path);
                    }
                    int first = content.indexOf(find);
                    if (first < 0 || content.indexOf(find, first + 1) >= 0) {
                        throw new IllegalStateException("replace: anchor must occur exactly once in " + path
                                + " (found " + (first < 0 ? 0 : "several") + "): " + find.lines().findFirst().orElse(""));
                    }
                    files.put(path, content.replace(find, op.path("with").asString()));
                }
                case "delete" -> files.remove(op.path("path").asString());
                default -> throw new IllegalArgumentException("unknown operation " + kind);
            }
        }

        List<ChangeSet.FileChange> changes = new java.util.ArrayList<>();
        files.forEach((path, content) -> {
            String before = original.get(path);
            if (!content.equals(before)) {
                changes.add(new ChangeSet.FileChange(path, before, content));
            }
        });
        original.keySet().stream().filter(p -> !files.containsKey(p))
                .forEach(p -> changes.add(new ChangeSet.FileChange(p, original.get(p), null)));

        var impl = Json.object();
        impl.put("attempt", ctx.execution());
        impl.put("note", attempt.path("note").asString());
        impl.put("faultInjection", attempt.path("faultInjection").asBoolean(false));
        impl.set("feedbackAddressed", Json.valueToTree(ctx.feedback()));
        impl.set("files", Json.valueToTree(changes.stream().map(c -> (c.isCreate() ? "A " : c.isDelete() ? "D " : "M ")
                + c.path()).toList()));
        JsonNode trace = attempt.has("traceability") ? attempt.path("traceability")
                : ctx.replay("implement").path("traceability");
        if (!trace.isObject()) {
            throw new IllegalStateException("replay traceability must map requirement ids to test names");
        }
        impl.set("traceability", trace);
        AgentResult result = new AgentResult().artifact("implementation", impl).changes(new ChangeSet(changes));
        attempt.path("decisions").forEach(d -> result.decision(d.path("topic").asString(), d.path("choice").asString(),
                d.path("rationale").asString(), d.path("alternatives").valueStream().map(JsonNode::asString).toList()));
        return result.summary("attempt " + ctx.execution() + ": " + changes.size() + " file change(s) - "
                + attempt.path("note").asString());
    }
}
