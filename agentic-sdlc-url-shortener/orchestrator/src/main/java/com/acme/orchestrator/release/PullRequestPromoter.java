package com.acme.orchestrator.release;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.acme.orchestrator.agents.Promoting;
import com.acme.orchestrator.engine.ContextStore;
import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.support.CommandRunner;

/**
 * Releases the way a team does: the approved change goes to a branch and a pull request on the repository that
 * holds the target, where CI runs and a person merges it. Merging is the final approval (the {@code merge}
 * stage waits for it); the deploy workflow ships what was merged.
 *
 * <p>Works in a temporary git worktree created from the remote base branch, so the local checkout (and anyone's
 * uncommitted work in it) is never touched. Refused, like a directory promotion, if the target on the base
 * branch is no longer the code the run started from: the change would overwrite someone else's merge.
 */
public final class PullRequestPromoter implements Promoting.Promoter {

    private static final Pattern PR_URL = Pattern.compile("https://\\S+/pull/(\\d+)");

    private final CommandRunner commands;
    private final String baseBranch;
    private final Path scratchRoot;
    private final Repositories repositories;

    public PullRequestPromoter(CommandRunner commands, String baseBranch, Path scratchRoot) {
        this(commands, baseBranch, scratchRoot, null);
    }

    /** @param repositories creates the run's repository at its first release; null for targets already in a repository */
    public PullRequestPromoter(CommandRunner commands, String baseBranch, Path scratchRoot, Repositories repositories) {
        this.commands = commands;
        this.baseBranch = baseBranch;
        this.scratchRoot = scratchRoot;
        this.repositories = repositories;
    }

    /** The repository holding the target. A new service's folder may not exist yet: ask git from its nearest parent. */
    private Path repositoryOf(Path target) {
        Path existing = target;
        while (existing != null && !Files.isDirectory(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            throw new IllegalStateException("no folder of " + target + " exists");
        }
        CommandRunner.Result top = commands.run(existing, "git", "rev-parse", "--show-toplevel");
        if (!top.ok()) {
            throw new IllegalStateException(target + " is not inside a git repository, so the release cannot be proposed "
                    + "as a pull request (set ORCHESTRATOR_RELEASE_MODE=directory to copy it there instead): "
                    + top.output().strip());
        }
        return Path.of(top.output().strip());
    }

    /**
     * The target's path inside the repository, with forward slashes. Compared on real paths, because git reports
     * the repository as {@code C:/...} while the target may be spelled {@code c:\...}.
     */
    static String pathInRepository(Path repo, Path target) {
        try {
            Path existing = target;
            Path rest = existing.getFileSystem().getPath("");
            while (!Files.exists(existing)) {
                rest = existing.getFileName().resolve(rest);
                existing = existing.getParent();
            }
            Path inRepo = repo.toRealPath().relativize(existing.toRealPath()).resolve(rest).normalize();
            if (inRepo.startsWith("..")) {
                throw new IllegalStateException(target + " is outside the repository " + repo);
            }
            return inRepo.toString().replace('\\', '/');
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Map<String, Object> promote(RunState state, Workspace workspace, ContextStore context) {
        Path target = Path.of(state.targetPath).toAbsolutePath().normalize();
        Map<String, Object> newRepository = new LinkedHashMap<>();
        if (state.repository != null && repositories != null && !repositories.exists(state.repository)) {
            // A new service: its repository is created now that a person approved its first release, with the
            // template the run started from as the first commit on main.
            String description = context.value("spec").map(s -> s.path("title").asString("")).orElse("")
                    .replaceAll("\\s+", " ").strip();
            repositories.create(state.repository, description.isEmpty() ? "Built by the agentic SDLC orchestrator" : description);
            newRepository.put("repositoryCreated", "https://github.com/" + state.repository);
        } else if (state.repository != null && repositories != null) {
            repositories.clone(state.repository); // the orchestrator's clone may have been removed since the run started
        }
        Path repo = repositoryOf(target);
        String rel = pathInRepository(repo, target);
        if (state.repository != null && !rel.isEmpty()) {
            // The target is the repository's clone; anything else would propose the change to the wrong repository
            // (e.g. the clone is missing and git finds an enclosing one).
            throw new IllegalStateException(target + " is not the root of " + state.repository + "'s clone (found it "
                    + "inside " + repo + " as '" + rel + "'); refusing to open a pull request on the wrong repository");
        }
        String branch = "agent/" + state.runId;
        commands.require(repo, "git", "fetch", "--quiet", "origin", baseBranch);

        Path tree = scratchRoot.resolve("release-" + state.runId);
        try {
            Files.createDirectories(scratchRoot);
            Workspace.deleteTree(tree);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        commands.require(repo, "git", "worktree", "add", "--quiet", "-B", branch, tree.toString(), "origin/" + baseBranch);
        try {
            Path targetInTree = rel.isEmpty() ? tree : tree.resolve(rel);
            String onBase = Workspace.treeHash(targetInTree);
            if (!onBase.equals(state.baselineHash)) {
                throw new IllegalStateException(rel + " on " + baseBranch + " changed since the run started (expected tree "
                        + state.baselineHash.substring(0, 12) + ", found " + onBase.substring(0, 12)
                        + "); start a new run from the current code");
            }
            Files.createDirectories(targetInTree);
            Workspace.mirror(workspace.root(), targetInTree);
            commands.require(tree, "git", "add", "--all", "--", rel.isEmpty() ? "." : rel);
            if (commands.run(tree, "git", "diff", "--cached", "--quiet").ok()) {
                throw new IllegalStateException("the release has no changes to propose");
            }
            ReleaseNotes notes = ReleaseNotes.of(state, context, rel);
            Path message = scratchRoot.resolve("release-" + state.runId + ".msg");
            Files.writeString(message, notes.commitMessage());
            commands.require(tree, "git", "commit", "--quiet", "--file", message.toString());
            String commit = commands.require(tree, "git", "rev-parse", "HEAD");
            commands.require(tree, "git", "push", "--quiet", "--force-with-lease", "origin", branch);

            Path body = scratchRoot.resolve("release-" + state.runId + ".md");
            Files.writeString(body, notes.pullRequestBody());
            CommandRunner.Result created = commands.run(tree, "gh", "pr", "create", "--base", baseBranch, "--head", branch,
                    "--title", notes.title(), "--body-file", body.toString());
            // A retried promotion finds its own pull request already open ("already exists: <url>"): reuse it.
            Matcher m = PR_URL.matcher(created.output());
            if (!m.find() || !(created.ok() || created.output().contains("already exists"))) {
                throw new IllegalStateException("gh pr create failed (exit " + created.exit() + "): " + created.output().strip());
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("mode", RunState.RELEASE_PULL_REQUEST);
            if (state.repository != null) {
                out.put("repository", state.repository);
            }
            out.putAll(newRepository);
            out.put("url", m.group());
            out.put("number", Integer.parseInt(m.group(1)));
            out.put("branch", branch);
            out.put("base", baseBranch);
            out.put("commit", commit);
            out.put("path", rel);
            out.put("version", notes.version());
            out.put("at", Instant.now().toString());
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            commands.run(repo, "git", "worktree", "remove", "--force", tree.toString());
        }
    }
}
