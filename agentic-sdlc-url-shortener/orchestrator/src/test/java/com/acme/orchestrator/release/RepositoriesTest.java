package com.acme.orchestrator.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.engine.ContextStore;
import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.support.CommandRunner;
import com.acme.orchestrator.support.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Services in their own repositories, against real git: bare repositories under {@code remotes/} stand in for
 * GitHub, and the {@code gh} calls that would reach it (view, create, pr create) are answered from them.
 */
class RepositoriesTest {

    @TempDir
    Path tmp;

    final List<List<String>> ghCalls = new ArrayList<>();

    Path remote(String repo) {
        return tmp.resolve("remotes").resolve(repo + ".git");
    }

    final CommandRunner commands = (dir, timeout, command) -> {
        if (command.getFirst().equals("gh")) {
            ghCalls.add(command);
            if (command.get(1).equals("repo") && command.get(2).equals("view")) {
                return new CommandRunner.Result(Files.isDirectory(remote(command.get(3))) ? 0 : 1, "");
            }
            if (command.get(1).equals("repo") && command.get(2).equals("create")) {
                try {
                    Files.createDirectories(remote(command.get(3)));
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return CommandRunner.SYSTEM.run(remote(command.get(3)), timeout,
                        List.of("git", "init", "--quiet", "--bare", "--initial-branch=main"));
            }
            return new CommandRunner.Result(0, "https://github.com/acme/new-service/pull/1\n");
        }
        // CI machines have no git identity: give commits one.
        List<String> git = new ArrayList<>(List.of("git", "-c", "user.name=Orchestrator", "-c", "user.email=bot@example.com"));
        git.addAll(command.subList(1, command.size()));
        return CommandRunner.SYSTEM.run(dir, timeout, git);
    };

    /** File text with line endings normalised (git on Windows checks files out with CRLF). */
    static String text(Path file) throws java.io.IOException {
        return Files.readString(file).replace("\r\n", "\n");
    }

    Repositories repositories() {
        return new Repositories(commands, tmp.resolve("repos"), repo -> remote(repo).toString());
    }

    String git(Path dir, String... args) {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        return CommandRunner.SYSTEM.require(dir, cmd.toArray(String[]::new));
    }

    @Test
    void aNewServiceStartsFromThePlatformTemplateAndItsRepositoryIsCreatedOnlyAtTheFirstRelease() throws Exception {
        Repositories repos = repositories();
        Path start = repos.prepare("acme/new-service", "A new service");
        assertThat(ghCalls).noneMatch(c -> c.contains("create")); // nothing on GitHub before a release is approved
        assertThat(Files.readString(start.resolve("README.md"))).contains("# new-service", "A new service", "ghcr.io/acme/new-service");
        assertThat(start.resolve(".github/workflows/ci.yml")).exists();
        // .github is platform-owned: not part of what the agents see or change.
        assertThat(Workspace.tree(start)).containsKeys("README.md", "Dockerfile", ".gitignore", ".gitleaks.toml")
                .doesNotContainKey(".github/workflows/ci.yml");

        // The run: its workspace starts from the template, and the agents add the service.
        RunState state = new RunState();
        state.runId = "build-new";
        state.repository = "acme/new-service";
        state.targetPath = start.toString();
        state.baselineHash = Workspace.treeHash(start);
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Workspace.copyTree(start, ws);
        Files.writeString(ws.resolve("pom.xml"), "<project/>\n");
        ContextStore context = ContextStore.open(tmp.resolve("context.json"));
        context.put("spec", "requirements", 1, Map.of(), Json.object().put("title", "A new service"));

        var promoted = new PullRequestPromoter(commands, "main", tmp.resolve("scratch"), repos)
                .promote(state, new Workspace(ws, Files.createDirectories(tmp.resolve("snaps"))), context);

        assertThat(promoted).containsEntry("repository", "acme/new-service")
                .containsEntry("repositoryCreated", "https://github.com/acme/new-service").containsEntry("path", "");
        assertThat(ghCalls).anyMatch(c -> c.containsAll(List.of("repo", "create", "acme/new-service", "--private")));
        // main holds the template; the service arrives on the release branch, with the platform files kept.
        assertThat(git(remote("acme/new-service"), "log", "--format=%s", "main")).isEqualTo("Start new-service from the platform template");
        assertThat(git(remote("acme/new-service"), "show", "main:.github/workflows/ci.yml")).contains("name: CI");
        assertThat(git(remote("acme/new-service"), "show", "agent/build-new:pom.xml")).isEqualTo("<project/>");
        assertThat(git(remote("acme/new-service"), "show", "agent/build-new:.github/workflows/deploy.yml")).contains("name: Deploy");
    }

    @Test
    void anExistingRepositoryIsWorkedOnFromAFreshCopyOfMainWhateverWasLeftInTheCache() throws Exception {
        // An existing service repository with one commit on main.
        Path seed = Files.createDirectories(tmp.resolve("seed"));
        Files.createDirectories(remote("acme/svc"));
        git(remote("acme/svc"), "init", "--quiet", "--bare", "--initial-branch=main");
        git(seed, "init", "--quiet", "--initial-branch=main");
        Files.writeString(seed.resolve("pom.xml"), "<project>v1</project>\n");
        git(seed, "add", "--all");
        git(seed, "-c", "user.name=Dev", "-c", "user.email=dev@example.com", "commit", "--quiet", "-m", "v1");
        git(seed, "push", "--quiet", remote("acme/svc").toString(), "main");

        Repositories repos = repositories();
        Path first = repos.prepare("acme/svc", "ignored for an existing repository");
        assertThat(text(first.resolve("pom.xml"))).isEqualTo("<project>v1</project>\n");

        // Someone merges a change; the cache meanwhile has leftovers.
        Files.writeString(seed.resolve("pom.xml"), "<project>v2</project>\n");
        git(seed, "-c", "user.name=Dev", "-c", "user.email=dev@example.com", "commit", "--quiet", "-am", "v2");
        git(seed, "push", "--quiet", remote("acme/svc").toString(), "main");
        Files.writeString(first.resolve("pom.xml"), "edited by hand");
        Files.writeString(first.resolve("stray.txt"), "left over");

        Path second = repos.prepare("acme/svc", "");
        assertThat(text(second.resolve("pom.xml"))).isEqualTo("<project>v2</project>\n");
        assertThat(second.resolve("stray.txt")).doesNotExist();
        assertThat(ghCalls).noneMatch(c -> c.contains("create"));
    }

    @Test
    void aReleaseFromACrlfWorkspaceChangesOnlyWhatTheAgentsChanged() throws Exception {
        // The workspace was copied from a Windows checkout (CRLF on disk); the repository stores LF.
        Files.createDirectories(remote("acme/svc"));
        git(remote("acme/svc"), "init", "--quiet", "--bare", "--initial-branch=main");
        Path seed = Files.createDirectories(tmp.resolve("seed"));
        git(seed, "init", "--quiet", "--initial-branch=main");
        git(seed, "config", "core.autocrlf", "false");
        Files.writeString(seed.resolve("pom.xml"), "<project>\n  <version>0.2.0</version>\n</project>\n");
        Files.writeString(seed.resolve("README.md"), "untouched\n");
        git(seed, "add", "--all");
        git(seed, "-c", "user.name=Dev", "-c", "user.email=dev@example.com", "commit", "--quiet", "-m", "v1");
        git(seed, "push", "--quiet", remote("acme/svc").toString(), "main");

        Repositories repos = repositories();
        Path clone = repos.prepare("acme/svc", "");
        Path ws = Files.createDirectories(tmp.resolve("ws-crlf"));
        Files.writeString(ws.resolve("README.md"), "untouched\r\n");
        Files.writeString(ws.resolve("pom.xml"), "<project>\r\n  <version>0.3.0</version>\r\n</project>\r\n");
        RunState state = new RunState();
        state.runId = "build-crlf";
        state.repository = "acme/svc";
        state.targetPath = clone.toString();
        state.baselineHash = Workspace.treeHash(clone);

        new PullRequestPromoter(commands, "main", tmp.resolve("scratch"), repos)
                .promote(state, new Workspace(ws, Files.createDirectories(tmp.resolve("snaps-crlf"))),
                        ContextStore.open(tmp.resolve("ctx-crlf.json")));

        assertThat(git(remote("acme/svc"), "diff", "--name-only", "main", "agent/build-crlf")).isEqualTo("pom.xml");
        assertThat(git(remote("acme/svc"), "show", "agent/build-crlf:pom.xml")).doesNotContain("\r").contains("0.3.0");
    }

    @Test
    void aRepositoryReleaseRefusesToProposeToAnEnclosingRepository() throws Exception {
        // The clone is gone and the target folder sits inside another repository (the orchestrator's own).
        Path outer = Files.createDirectories(tmp.resolve("outer"));
        git(outer, "init", "--quiet", "--initial-branch=main");
        Files.createDirectories(remote("acme/svc"));
        git(remote("acme/svc"), "init", "--quiet", "--bare", "--initial-branch=main");
        RunState state = new RunState();
        state.runId = "build-wrong";
        state.repository = "acme/svc";
        state.targetPath = Files.createDirectories(outer.resolve("repos/acme/svc")).toString();
        state.baselineHash = Workspace.treeHash(Path.of(state.targetPath));
        // No real clone is possible here (the bare remote is empty), so the release must refuse, not guess.
        assertThatThrownBy(() -> new PullRequestPromoter(commands, "main", tmp.resolve("scratch"),
                new Repositories(commands, outer.resolve("repos"), repo -> remote(repo).toString()))
                .promote(state, new Workspace(Files.createDirectories(tmp.resolve("ws-w")),
                        Files.createDirectories(tmp.resolve("snaps-w"))), ContextStore.open(tmp.resolve("ctx-w.json"))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ghCalls).noneMatch(c -> c.contains("pr"));
    }

    @Test
    void repositoryNamesAreOwnerSlashName() {
        assertThat(Repositories.validate(" acme/svc ")).isEqualTo("acme/svc");
        assertThatThrownBy(() -> Repositories.validate("svc")).hasMessageContaining("owner/name");
        assertThatThrownBy(() -> Repositories.validate("acme/svc; rm -rf /")).hasMessageContaining("owner/name");
    }
}
