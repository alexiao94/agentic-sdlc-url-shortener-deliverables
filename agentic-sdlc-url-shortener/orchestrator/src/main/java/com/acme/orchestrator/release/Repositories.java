package com.acme.orchestrator.release;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.support.CommandRunner;

/**
 * The services the orchestrator builds live in their own GitHub repositories, as they would in a company:
 * the orchestrator is the platform, each service is a product with its own CI, deploy, reviews and history.
 *
 * <p>A run on an existing repository starts from a fresh copy of its {@code main} (the orchestrator keeps a
 * clone per repository in its cache folder, and resets it to {@code origin/main} before each run: never anyone's
 * working copy). A run that names a repository which does not exist yet starts from the platform template
 * (CI and deploy workflows, Dockerfile, secret-scan rules); the repository is created, private, only when the
 * first release is approved, so nothing leaves the sandbox before a person says so.
 */
public final class Repositories {

    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");

    /** Template files, from {@code repo-template/} in the jar. {@code .github/} is platform-owned and never in a run's workspace. */
    static final List<String> TEMPLATE = List.of(".github/workflows/ci.yml", ".github/workflows/deploy.yml", ".gitignore",
            ".gitleaks.toml", "Dockerfile", "README.md");

    private final CommandRunner commands;
    private final Path cache;
    private final Function<String, String> remoteUrl;

    public Repositories(CommandRunner commands, Path cache) {
        this(commands, cache, repo -> "https://github.com/" + repo + ".git");
    }

    Repositories(CommandRunner commands, Path cache, Function<String, String> remoteUrl) {
        this.commands = commands;
        this.cache = cache.toAbsolutePath().normalize();
        this.remoteUrl = remoteUrl;
    }

    public static String validate(String repo) {
        if (repo == null || !NAME.matcher(repo.strip()).matches()) {
            throw new IllegalArgumentException("a repository is written owner/name, e.g. alexiao94/shortener-service: '"
                    + repo + "'");
        }
        return repo.strip();
    }

    /** Where the orchestrator keeps its copy of the repository. */
    public Path local(String repo) {
        return cache.resolve(validate(repo));
    }

    public boolean exists(String repo) {
        return commands.run(existing(cache), "gh", "repo", "view", validate(repo),
                "--json", "name").ok();
    }

    /**
     * The code a run starts from. An existing repository: its {@code main}, freshly fetched. A new one: the
     * platform template, written into the cache folder (not yet a git repository).
     */
    public Path prepare(String repo, String description) {
        Path dir = local(repo);
        if (exists(repo)) {
            clone(repo);
            // The orchestrator's own copy: reset it to what is on main, whatever a previous run left behind
            // (dropping the index first rewrites files a CRLF-converting checkout left on disk).
            commands.require(dir, "git", "checkout", "--quiet", "--force", "--detach", "origin/main");
            commands.require(dir, "git", "rm", "-r", "--cached", "--quiet", "--ignore-unmatch", ".");
            commands.require(dir, "git", "reset", "--quiet", "--hard", "origin/main");
            commands.require(dir, "git", "clean", "-fdq");
        } else if (!Files.isDirectory(dir.resolve(".git"))) {
            Workspace.deleteTree(dir);
            Workspace.writeTree(template(repo, description), dir);
        }
        return dir;
    }

    /**
     * Makes sure the orchestrator's clone of an existing repository is there and fetched, with files exactly as
     * stored (no CRLF conversion on Windows), so agents, gates and releases see the same bytes.
     */
    public Path clone(String repo) {
        Path dir = local(repo);
        try {
            if (!Files.isDirectory(dir.resolve(".git"))) {
                Workspace.deleteTree(dir);
                Files.createDirectories(dir.getParent());
                commands.require(dir.getParent(), "git", "clone", "--quiet", "--config", "core.autocrlf=false",
                        remoteUrl.apply(repo), dir.toString());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        commands.require(dir, "git", "config", "core.autocrlf", "false");
        commands.require(dir, "git", "fetch", "--quiet", "origin");
        return dir;
    }

    /**
     * Creates the repository (private) with the template as the first commit on {@code main}, so the first
     * release can be proposed to it as a pull request. Called when a person approves that release.
     */
    public void create(String repo, String description) {
        Path dir = local(repo);
        if (!Files.isDirectory(dir.resolve(".git"))) {
            commands.require(dir, "git", "init", "--quiet", "--initial-branch=main");
        }
        commands.require(dir, "gh", "repo", "create", validate(repo), "--private", "--description",
                description.length() > 300 ? description.substring(0, 297) + "..." : description);
        commands.require(dir, "git", "add", "--all");
        commands.require(dir, "git", "commit", "--quiet", "-m", "Start " + repo.substring(repo.indexOf('/') + 1)
                + " from the platform template", "-m", "CI and deploy workflows, Dockerfile and secret-scan rules. "
                + "The service itself arrives as a pull request from the orchestrator run that created this repository.");
        commands.require(dir, "git", "remote", "add", "origin", remoteUrl.apply(repo));
        commands.require(dir, "git", "push", "--quiet", "--set-upstream", "origin", "main");
    }

    /** The platform template for a new repository, with its name and description filled in. */
    public static Map<String, String> template(String repo, String description) {
        Map<String, String> files = new LinkedHashMap<>();
        for (String path : TEMPLATE) {
            try (InputStream in = Repositories.class.getClassLoader().getResourceAsStream("repo-template/" + path)) {
                if (in == null) {
                    throw new IllegalStateException("repository template file repo-template/" + path + " is missing");
                }
                files.put(path, new String(in.readAllBytes(), StandardCharsets.UTF_8)
                        .replace("{{repository}}", repo.toLowerCase(java.util.Locale.ROOT))
                        .replace("{{name}}", repo.substring(repo.indexOf('/') + 1))
                        .replace("{{description}}", description.strip()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return files;
    }

    private static Path existing(Path dir) {
        Path p = dir;
        while (p != null && !Files.isDirectory(p)) {
            p = p.getParent();
        }
        return p == null ? Path.of(".").toAbsolutePath() : p;
    }
}
