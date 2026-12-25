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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Releasing by pull request, against real git: a bare repository stands in for GitHub, and only the {@code gh}
 * call that would open the PR is faked.
 */
class ReleaseFlowTest {

    @TempDir
    Path tmp;

    Path origin;
    Path clone;
    final List<List<String>> ghCalls = new ArrayList<>();
    final CommandRunner commands = (dir, timeout, command) -> {
        if (command.getFirst().equals("gh")) {
            ghCalls.add(command);
            return new CommandRunner.Result(0, "https://github.com/acme/shortener/pull/7\n");
        }
        return CommandRunner.SYSTEM.run(dir, timeout, command);
    };

    @BeforeEach
    void repository() throws Exception {
        origin = tmp.resolve("origin.git");
        clone = tmp.resolve("repo");
        Files.createDirectories(origin);
        Files.createDirectories(clone.resolve("svc"));
        git(origin, "init", "--quiet", "--bare", "--initial-branch=main");
        git(clone, "init", "--quiet", "--initial-branch=main");
        git(clone, "config", "user.email", "dev@example.com");
        git(clone, "config", "user.name", "Dev");
        Files.writeString(clone.resolve("svc/a.txt"), "one\n");
        Files.writeString(clone.resolve("README.md"), "repo\n");
        git(clone, "add", "--all");
        git(clone, "commit", "--quiet", "-m", "initial");
        git(clone, "remote", "add", "origin", origin.toString());
        git(clone, "push", "--quiet", "origin", "main");
    }

    String git(Path dir, String... args) {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        return CommandRunner.SYSTEM.require(dir, cmd.toArray(String[]::new));
    }

    RunState run(String id) {
        RunState s = new RunState();
        s.runId = id;
        s.targetPath = clone.resolve("svc").toString();
        s.baselineHash = Workspace.treeHash(clone.resolve("svc"));
        s.releaseMode = RunState.RELEASE_PULL_REQUEST;
        return s;
    }

    Workspace workspace(Map<String, String> files) throws Exception {
        Path root = Files.createDirectories(tmp.resolve("ws-" + System.nanoTime()));
        for (var f : files.entrySet()) {
            Files.createDirectories(root.resolve(f.getKey()).getParent());
            Files.writeString(root.resolve(f.getKey()), f.getValue());
        }
        return new Workspace(root, Files.createDirectories(tmp.resolve("snaps-" + System.nanoTime())));
    }

    ContextStore context() {
        ContextStore c = ContextStore.open(tmp.resolve("context-" + System.nanoTime() + ".json"));
        var spec = Json.object().put("title", "Add a web interface").put("source", "Make it usable in a browser");
        spec.set("requirements", Json.array().add(Json.object().put("id", "REQ-1").put("statement", "Shorten a link in a browser")));
        c.put("spec", "requirements", 1, Map.of(), spec);
        var readiness = Json.object().put("version", "0.2.0").put("rollbackPlan", "Redeploy shortener-service:0.1.0.");
        readiness.set("checks", Json.array().add(Json.object().put("name", "tests-green").put("passed", true).put("detail", "300/300 passed")));
        c.put("releaseReadiness", "release", 1, Map.of(), readiness);
        return c;
    }

    @Test
    void anApprovedReleaseBecomesABranchAndAPullRequestWithoutTouchingTheLocalCheckout() throws Exception {
        RunState state = run("build-1");
        var promoted = new PullRequestPromoter(commands, "main", tmp.resolve("scratch"))
                .promote(state, workspace(Map.of("a.txt", "two\n", "web/index.html", "<h1>hi</h1>\n")), context());

        assertThat(promoted).containsEntry("url", "https://github.com/acme/shortener/pull/7").containsEntry("number", 7)
                .containsEntry("branch", "agent/build-1").containsEntry("path", "svc").containsEntry("version", "0.2.0");
        // The branch on the remote holds the release, under the target's path in the repository.
        assertThat(git(origin, "show", "agent/build-1:svc/a.txt")).isEqualTo("two");
        assertThat(git(origin, "show", "agent/build-1:svc/web/index.html")).isEqualTo("<h1>hi</h1>");
        assertThat(git(origin, "show", "agent/build-1:README.md")).isEqualTo("repo"); // the rest of the repo is untouched
        assertThat(git(origin, "log", "-1", "--format=%B", "agent/build-1")).contains("svc 0.2.0: Add a web interface", "REQ-1", "build-1");
        // main is not changed: the merge is a person's decision on GitHub.
        assertThat(git(origin, "show", "main:svc/a.txt")).isEqualTo("one");
        // The local checkout is not touched, and the temporary worktree is gone.
        assertThat(Files.readString(clone.resolve("svc/a.txt"))).isEqualTo("one\n");
        assertThat(git(clone, "worktree", "list").lines().count()).isEqualTo(1);

        List<String> create = ghCalls.getFirst();
        assertThat(create).containsSequence("pr", "create").containsSequence("--base", "main").containsSequence("--head", "agent/build-1");
        String body = Files.readString(Path.of(create.get(create.indexOf("--body-file") + 1)));
        assertThat(body).contains("Merging it releases 0.2.0", "REQ-1", "| tests-green | pass | 300/300 passed |",
                "Redeploy shortener-service:0.1.0.");
    }

    @Test
    void aReleaseIsRefusedWhenMainChangedTheTargetSinceTheRunStarted() throws Exception {
        RunState state = run("build-2"); // baseline: a.txt = one
        Files.writeString(clone.resolve("svc/a.txt"), "someone else's change\n");
        git(clone, "commit", "--quiet", "-am", "concurrent change");
        git(clone, "push", "--quiet", "origin", "main");

        assertThatThrownBy(() -> new PullRequestPromoter(commands, "main", tmp.resolve("scratch"))
                .promote(state, workspace(Map.of("a.txt", "two\n")), context()))
                .hasMessageContaining("svc on main changed since the run started");
        assertThat(ghCalls).isEmpty();
        assertThat(git(origin, "branch", "--list", "agent/build-2")).isEmpty(); // nothing pushed
    }

    @Test
    void aNewServiceWhoseFolderDoesNotExistYetIsProposedUnderThatFolder() throws Exception {
        RunState state = run("build-new");
        state.targetPath = clone.resolve("services/new-service").toString(); // greenfield: nothing there yet
        state.baselineHash = Workspace.treeHash(clone.resolve("services/new-service"));
        var promoted = new PullRequestPromoter(commands, "main", tmp.resolve("scratch"))
                .promote(state, workspace(Map.of("pom.xml", "<project/>\n")), context());
        assertThat(promoted).containsEntry("path", "services/new-service");
        assertThat(git(origin, "show", "agent/build-new:services/new-service/pom.xml")).isEqualTo("<project/>");
        assertThat(Files.exists(clone.resolve("services"))).isFalse(); // still not created locally
    }

    @Test
    void aTargetOutsideAnyRepositoryIsRefusedWithTheWayOut() throws Exception {
        RunState state = run("build-x");
        Path outside = Files.createDirectories(tmp.resolve("not-a-repo/svc"));
        state.targetPath = outside.toString();
        assertThatThrownBy(() -> new PullRequestPromoter(commands, "main", tmp.resolve("scratch"))
                .promote(state, workspace(Map.of("a.txt", "x\n")), context()))
                .hasMessageContaining("not inside a git repository").hasMessageContaining("ORCHESTRATOR_RELEASE_MODE=directory");
    }

    @Test
    void aReleaseWithNothingToChangeIsRefused() throws Exception {
        RunState state = run("build-3");
        assertThatThrownBy(() -> new PullRequestPromoter(commands, "main", tmp.resolve("scratch"))
                .promote(state, workspace(Map.of("a.txt", "one\n")), context()))
                .hasMessageContaining("no changes");
    }

    @Test
    void pullRequestStateAndChecksAreReadFromGitHub() {
        var pr = Json.MAPPER.readTree("""
                {"url":"https://github.com/acme/shortener/pull/7","number":7,"state":"OPEN","mergedBy":null,
                 "reviewDecision":"","statusCheckRollup":[
                   {"name":"shortener-service tests","status":"COMPLETED","conclusion":"SUCCESS"},
                   {"name":"orchestrator tests","status":"IN_PROGRESS","conclusion":""},
                   {"context":"legacy/status","state":"SUCCESS"}]}""");
        PullRequests.Status running = PullRequests.parse(pr);
        assertThat(running.checks()).isEqualTo("pending");
        assertThat(running.merged()).isFalse();

        var failed = Json.MAPPER.readTree("""
                {"url":"u","number":7,"state":"OPEN","statusCheckRollup":[
                   {"name":"shortener-service tests","status":"COMPLETED","conclusion":"FAILURE"},
                   {"name":"secret scan","status":"COMPLETED","conclusion":"SUCCESS"}]}""");
        assertThat(PullRequests.parse(failed).checks()).isEqualTo("failing");
        assertThat(PullRequests.parse(failed).failedChecks()).containsExactly("shortener-service tests");

        var merged = PullRequests.parse(Json.MAPPER.readTree("""
                {"url":"u","number":7,"state":"MERGED","mergedBy":{"login":"alex"},"mergeCommit":{"oid":"abc123"},
                 "statusCheckRollup":[{"name":"t","status":"COMPLETED","conclusion":"SUCCESS"}]}"""));
        assertThat(merged.merged()).isTrue();
        assertThat(merged.mergedBy()).isEqualTo("alex");
        assertThat(merged.mergeCommit()).isEqualTo("abc123");
        assertThat(merged.checks()).isEqualTo("passing");
    }
}
