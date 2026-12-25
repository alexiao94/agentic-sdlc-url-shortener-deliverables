package com.acme.orchestrator.agents.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.agents.ActivityLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The progress feed people watch: each agent step in plain words, never file contents. */
class ToolActivityTest {

    @TempDir
    Path tmp;

    static LlmGateway.Tool tool(String name, String result) {
        return new LlmGateway.Tool(name, name, Map.of(), List.of(), args -> result);
    }

    @Test
    void eachToolCallIsRecordedInPlainWordsWithItsOutcome() {
        Path file = ActivityLog.file(tmp.resolve("activity"), "task-T1", 2);
        ActivityLog log = ActivityLog.at(file);
        var tools = ToolActivity.wrap(List.of(
                tool("read_file", "class A {}"),
                tool("write_file", "Written: src/A.java"),
                tool("delete_file", "REJECTED by policy, nothing was written:\n- [BLOCK] CC-001 src/V1.sql - released migration"),
                tool("run_tests", "Tests: 12 run, 12 passed, 0 failed, 0 skipped"),
                tool("search", "ERROR: invalid regular expression: x")), log);
        tools.get(0).handler().apply(Map.of("path", "src/A.java"));
        tools.get(1).handler().apply(Map.of("path", "src/A.java", "content", "SECRET-CONTENT\nline 2\n"));
        tools.get(2).handler().apply(Map.of("path", "src/V1.sql"));
        tools.get(3).handler().apply(Map.of());
        tools.get(4).handler().apply(Map.of("pattern", "("));
        ToolActivity.narration(log).onTurn(3, "Now adding the\ncontroller.");
        ToolActivity.narration(log).onTurn(4, "  ");   // nothing said: nothing recorded

        var entries = ActivityLog.read(file, 50);
        assertThat(entries).extracting(ActivityLog.Entry::kind)
                .containsExactly("read", "write", "blocked", "tests", "tests", "error", "model");
        assertThat(entries).extracting(ActivityLog.Entry::text).containsExactly(
                "Reading src/A.java",
                "Writing src/A.java (2 lines)",
                "Policy blocked deleting src/V1.sql: [BLOCK] CC-001 src/V1.sql - released migration",
                "Running the full test suite",
                "Tests: 12 run, 12 passed, 0 failed, 0 skipped",
                "Searching for /(/: ERROR: invalid regular expression: x",
                "Turn 3: Now adding the controller.");
        // Paths and one-line results only: a file's content never reaches the feed.
        assertThat(entries.toString()).doesNotContain("SECRET-CONTENT");
    }

    @Test
    void readingKeepsTheLatestStepsAndSkipsALineStillBeingWritten() throws Exception {
        Path file = ActivityLog.file(tmp, "verify", 1);
        ActivityLog log = ActivityLog.at(file);
        for (int i = 1; i <= 5; i++) {
            log.note("note", "step " + i);
        }
        Files.writeString(file, "{\"ts\":\"2026", java.nio.file.StandardOpenOption.APPEND);
        assertThat(ActivityLog.read(file, 3)).extracting(ActivityLog.Entry::text).containsExactly("step 4", "step 5");
        assertThat(ActivityLog.read(tmp.resolve("missing.jsonl"), 3)).isEmpty();
        ActivityLog.NONE.note("note", "ignored");   // no feed: no file, no error
    }

    @Test
    void longTextsAreShortened() {
        Path file = ActivityLog.file(tmp, "s", 1);
        ActivityLog.at(file).note("model", "x".repeat(2_000));
        assertThat(ActivityLog.read(file, 1).getFirst().text()).hasSize(ActivityLog.MAX_TEXT).endsWith("...");
    }
}
