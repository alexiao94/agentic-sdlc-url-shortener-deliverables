package com.acme.orchestrator.engine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.support.Json;
import com.github.difflib.DiffUtils;
import com.github.difflib.UnifiedDiffUtils;

/**
 * The staging copy of the codebase a run works on. The real target is only
 * touched by promotion. Snapshots make every mutation reversible: the
 * coordinator snapshots before applying a ChangeSet and restores on failure.
 */
public final class Workspace {

    /** Build output, local databases and IDE files are never part of the source tree. */
    /** Never part of a workspace. {@code .github} is platform-owned (CI, deploy): agents do not see or change it. */
    private static final Set<String> IGNORED_DIRS = Set.of("target", "data", ".idea", ".vscode", ".git", ".github",
            "node_modules");

    private final Path root;
    private final Path snapshots;

    public Workspace(Path root, Path snapshots) {
        this.root = root;
        this.snapshots = snapshots;
        try {
            Files.createDirectories(root);
            Files.createDirectories(snapshots);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Path root() {
        return root;
    }

    public Map<String, String> tree() {
        return tree(root);
    }

    public String treeHash() {
        return treeHash(root);
    }

    public String read(String rel) {
        try {
            Path p = resolve(rel);
            return Files.exists(p) ? Files.readString(p, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Files whose current content is not what the change was computed against (its {@code before}): another
     * change landed on them since the stage took its snapshot. Applying would silently overwrite that work.
     */
    public List<String> conflicts(ChangeSet changeSet) {
        List<String> out = new java.util.ArrayList<>();
        for (ChangeSet.FileChange change : changeSet.changes()) {
            // Agents see files with line endings normalised (tree()); a checkout on Windows may have CRLF on
            // disk. Only a difference in content is a conflict.
            if (!java.util.Objects.equals(lf(read(change.path())), lf(change.before()))) {
                out.add(change.path());
            }
        }
        return out;
    }

    private static String lf(String text) {
        return text == null ? null : text.replace("\r\n", "\n");
    }

    public void apply(ChangeSet changeSet) {
        for (ChangeSet.FileChange change : changeSet.changes()) {
            Path p = resolve(change.path());
            try {
                if (change.isDelete()) {
                    Files.deleteIfExists(p);
                } else {
                    Files.createDirectories(p.getParent());
                    Files.writeString(p, change.after(), StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    public String snapshot(String label) {
        Path dest = snapshots.resolve(label);
        deleteTree(dest);
        try {
            Files.createDirectories(dest); // an empty workspace is a valid snapshot
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        copyTree(root, dest);
        return label;
    }

    public void restore(String label) {
        Path src = snapshots.resolve(label);
        if (!Files.isDirectory(src)) {
            throw new IllegalStateException("No snapshot " + label);
        }
        deleteTree(root);
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        copyTree(src, root);
    }

    /** Resolves a workspace-relative path, refusing anything that escapes the workspace. */
    public Path resolve(String rel) {
        Path p = root.resolve(rel).normalize();
        if (!p.startsWith(root.normalize())) {
            throw new SecurityException("Path escapes workspace: " + rel);
        }
        return p;
    }

    // ---- static tree utilities -------------------------------------------------------

    public static Map<String, String> tree(Path dir) {
        Map<String, String> out = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                    return !d.equals(dir) && IGNORED_DIRS.contains(d.getFileName().toString())
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) throws IOException {
                    if (f.getFileName().toString().equals(".git")) {
                        return FileVisitResult.CONTINUE; // a git worktree's pointer file, not source
                    }
                    out.put(dir.relativize(f).toString().replace('\\', '/'),
                            Files.readString(f, StandardCharsets.UTF_8).replace("\r\n", "\n"));
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    public static String treeHash(Path dir) {
        StringBuilder sb = new StringBuilder();
        tree(dir).forEach((path, content) -> sb.append(path).append('\0').append(Json.sha256(content)).append('\n'));
        return Json.sha256(sb.toString());
    }

    public static void copyTree(Path src, Path dest) {
        tree(src).keySet().forEach(rel -> {
            try {
                Path target = dest.resolve(rel);
                Files.createDirectories(target.getParent());
                Files.copy(src.resolve(rel), target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    public static void writeTree(Map<String, String> files, Path dest) {
        files.forEach((rel, content) -> {
            try {
                Path target = dest.resolve(rel);
                Files.createDirectories(target.getParent());
                Files.writeString(target, content, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /**
     * Makes {@code dest}'s source tree identical to {@code src} (ignored dirs in dest are kept). Files are written
     * as the agents and gates saw them, with LF line endings, so a workspace copied from a Windows (CRLF) checkout
     * does not show every untouched file as changed.
     */
    public static void mirror(Path src, Path dest) {
        Map<String, String> files = tree(src);
        tree(dest).keySet().stream().filter(rel -> !files.containsKey(rel)).forEach(rel -> {
            try {
                Files.deleteIfExists(dest.resolve(rel));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        writeTree(files, dest);
    }

    public static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList();
            for (Path p : paths) {
                p.toFile().setWritable(true);
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static DiffSummary diff(Map<String, String> before, Map<String, String> after) {
        Set<String> paths = new TreeSet<>(before.keySet());
        paths.addAll(after.keySet());
        StringBuilder patch = new StringBuilder();
        List<String> added = new ArrayList<>();
        List<String> modified = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        int linesAdded = 0;
        int linesRemoved = 0;
        for (String path : paths) {
            String a = before.get(path);
            String b = after.get(path);
            if (a != null && a.equals(b)) {
                continue;
            }
            if (a == null) {
                added.add(path);
            } else if (b == null) {
                deleted.add(path);
            } else {
                modified.add(path);
            }
            List<String> aLines = a == null ? List.of() : a.lines().toList();
            List<String> bLines = b == null ? List.of() : b.lines().toList();
            var unified = UnifiedDiffUtils.generateUnifiedDiff(a == null ? "/dev/null" : "a/" + path,
                    b == null ? "/dev/null" : "b/" + path, aLines, DiffUtils.diff(aLines, bLines), 3);
            for (String line : unified) {
                patch.append(line).append('\n');
                if (line.startsWith("+") && !line.startsWith("+++")) {
                    linesAdded++;
                } else if (line.startsWith("-") && !line.startsWith("---")) {
                    linesRemoved++;
                }
            }
        }
        return new DiffSummary(added, modified, deleted, linesAdded, linesRemoved, patch.toString());
    }

    public record DiffSummary(List<String> added, List<String> modified, List<String> deleted, int linesAdded,
                              int linesRemoved, String patch) {
        public int filesChanged() {
            return added.size() + modified.size() + deleted.size();
        }
    }
}
