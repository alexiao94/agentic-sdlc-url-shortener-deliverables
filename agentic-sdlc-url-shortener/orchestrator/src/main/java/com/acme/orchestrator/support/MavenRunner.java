package com.acme.orchestrator.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Runs Maven in an isolated scratch copy of the workspace. This is the one
 * place the orchestrator launches a process: the command is fixed (no agent
 * or user text is passed to a shell) and every run has a hard timeout.
 */
@Component
public class MavenRunner {

    private final String command;
    private final boolean offline;

    public MavenRunner(@Value("${orchestrator.maven.command:}") String command,
                       @Value("${orchestrator.maven.offline:false}") boolean offline) {
        this.command = command.isBlank()
                ? (System.getProperty("os.name").toLowerCase().contains("win") ? "mvn.cmd" : "mvn")
                : command;
        this.offline = offline;
    }

    public record Result(int exitCode, String outputTail, long millis) {
        public boolean ok() {
            return exitCode == 0;
        }
    }

    public Result run(Path projectDir, int timeoutSeconds, String... goals) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of(command, "-B", "-q", "-Dstyle.color=never"));
        if (offline) {
            cmd.add("-o");
        }
        cmd.addAll(List.of(goals));
        Path log = Files.createTempFile("mvn-", ".log");
        long start = System.currentTimeMillis();
        Process process = new ProcessBuilder(cmd).directory(projectDir.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            boolean finished;
            try {
                finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException cancelled) {
                // The stage was cancelled (superseded or safe stop): never leave an orphaned build behind.
                kill(process);
                throw cancelled;
            }
            if (!finished) {
                kill(process);
                return new Result(-1, "Maven timed out after " + timeoutSeconds + "s", System.currentTimeMillis() - start);
            }
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
            String tail = String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size()));
            return new Result(process.exitValue(), tail, System.currentTimeMillis() - start);
        } finally {
            try {
                Files.deleteIfExists(log);
            } catch (IOException ignored) {
                // still held by a dying process; the temp dir is cleaned by the OS
            }
        }
    }

    private static void kill(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.onExit().get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // best effort
        }
    }
}
