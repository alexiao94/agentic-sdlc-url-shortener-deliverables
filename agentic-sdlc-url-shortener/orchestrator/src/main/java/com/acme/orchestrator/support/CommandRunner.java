package com.acme.orchestrator.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs an external command (git, gh, docker) and captures its output. An interface so the release flow can be
 * tested without GitHub: tests substitute the commands that would reach the network.
 */
@FunctionalInterface
public interface CommandRunner {

    Result run(Path dir, Duration timeout, List<String> command);

    default Result run(Path dir, String... command) {
        return run(dir, Duration.ofMinutes(2), List.of(command));
    }

    /** Runs the command and fails with its output when it exits non-zero. */
    default String require(Path dir, String... command) {
        Result r = run(dir, command);
        if (!r.ok()) {
            throw new IllegalStateException(String.join(" ", command) + " failed (exit " + r.exit() + "): " + r.output().strip());
        }
        return r.output().strip();
    }

    record Result(int exit, String output) {
        public boolean ok() {
            return exit == 0;
        }
    }

    /** The real thing: a child process with stderr merged into stdout, killed at the timeout. */
    CommandRunner SYSTEM = (dir, timeout, command) -> {
        try {
            Process p = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
            p.getOutputStream().close();
            var out = new java.io.ByteArrayOutputStream();
            Thread reader = Thread.ofVirtual().start(() -> {
                try (var in = p.getInputStream()) {
                    in.transferTo(out);
                } catch (IOException ignored) {
                    // the process was killed at the timeout
                }
            });
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return new Result(124, "timed out after " + timeout);
            }
            reader.join(5_000);
            return new Result(p.exitValue(), out.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new Result(127, command.getFirst() + " could not be started: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(130, "interrupted");
        }
    };
}
