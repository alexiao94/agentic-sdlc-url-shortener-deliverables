package com.acme.orchestrator.agents.llm;

import java.util.List;
import java.util.Map;

import com.acme.orchestrator.agents.ActivityLog;

/**
 * Reports a coding agent's steps to the run's activity feed: each tool call in plain words, and what came of
 * it when that matters to a person watching (a write the policy rejected, a test result, an error). Only
 * paths, patterns and one-line results are recorded, never file contents.
 */
final class ToolActivity {

    private ToolActivity() {
    }

    /** {@code tools}, each reporting its calls to {@code activity}. */
    static List<LlmGateway.Tool> wrap(List<LlmGateway.Tool> tools, ActivityLog activity) {
        return tools.stream().map(t -> new LlmGateway.Tool(t.name(), t.description(), t.parameters(), t.required(),
                args -> {
                    boolean slow = t.name().equals("run_tests");
                    if (slow) {
                        activity.note("tests", describe(t.name(), args));   // before: it takes minutes
                    }
                    String result = t.handler().apply(args);
                    record(activity, t.name(), args, result, slow);
                    return result;
                })).toList();
    }

    /** The model's own words on a turn, if it wrote any: what it is about to do, or why. */
    static LlmGateway.TurnListener narration(ActivityLog activity) {
        return new LlmGateway.TurnListener() {
            @Override
            public void onTurn(int turn, String text) {
                if (text != null && !text.isBlank()) {
                    activity.note("model", "Turn " + turn + ": " + text.replace('\n', ' '));
                }
            }

            /** The provider's summary of the model's reasoning on the turn, shown as it happens. */
            @Override
            public void onThinking(int turn, String summary) {
                if (summary != null && !summary.isBlank()) {
                    activity.note("thinking", "Turn " + turn + ": " + summary.replace('\n', ' '));
                }
            }
        };
    }

    private static void record(ActivityLog activity, String tool, Map<String, String> args, String result, boolean slow) {
        String first = result == null ? "" : result.lines().findFirst().orElse("");
        if (result != null && result.startsWith("REJECTED")) {
            String reason = result.lines().skip(1).findFirst().orElse(first).replaceFirst("^- ", "");
            String what = describe(tool, args);
            activity.note("blocked", "Policy blocked " + Character.toLowerCase(what.charAt(0)) + what.substring(1) + ": " + reason);
        } else if (first.startsWith("ERROR")) {
            activity.note("error", describe(tool, args) + ": " + first);
        } else if (slow) {
            activity.note(first.contains("0 failed") ? "tests" : "error", first);
        } else {
            activity.note(kind(tool), describe(tool, args));
        }
    }

    private static String kind(String tool) {
        return switch (tool) {
            case "read_file", "list_files" -> "read";
            case "search" -> "search";
            case "write_file" -> "write";
            case "delete_file" -> "delete";
            case "finish" -> "done";
            default -> "note";
        };
    }

    static String describe(String tool, Map<String, String> args) {
        String path = args.getOrDefault("path", "");
        String prefix = args.getOrDefault("prefix", "");
        return switch (tool) {
            case "list_files" -> "Listing files" + (prefix.isBlank() ? "" : " under " + prefix);
            case "read_file" -> "Reading " + path;
            case "search" -> "Searching for /" + args.getOrDefault("pattern", "") + "/" + (prefix.isBlank() ? "" : " in " + prefix);
            case "write_file" -> "Writing " + path + " (" + lines(args.get("content")) + " lines)";
            case "delete_file" -> "Deleting " + path;
            case "run_tests" -> {
                String filter = args.getOrDefault("test", "");
                yield filter == null || filter.isBlank() ? "Running the full test suite" : "Running tests " + filter;
            }
            case "finish" -> "Reported its work: " + args.getOrDefault("summary", "");
            default -> tool;
        };
    }

    private static long lines(String content) {
        return content == null || content.isEmpty() ? 0 : content.lines().count();
    }
}
