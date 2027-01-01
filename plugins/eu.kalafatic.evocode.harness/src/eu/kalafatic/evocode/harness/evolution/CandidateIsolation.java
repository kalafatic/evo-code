package eu.kalafatic.evocode.harness.evolution;

import eu.kalafatic.evocode.repositories.git.JGitEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;

/**
 * Candidate isolation: provisions an independent working environment for one evolutionary
 * candidate by copying the shared baseline repository (excluding its {@code .git} directory)
 * into a candidate-specific directory and initializing a fresh Git repository there. Each
 * candidate therefore has the same explicit baseline and an independent source state; one
 * candidate can never contaminate another. Isolation is a plain filesystem copy — no unsafe
 * Git or filesystem manipulation.
 */
public final class CandidateIsolation {

    private final JGitEngine git;

    public CandidateIsolation(JGitEngine git) {
        this.git = Objects.requireNonNull(git, "git");
    }

    /** Returns the candidate working directory (a fresh Git repository over the baseline). */
    public Path isolate(Path baselineRepoDir, Path isolationRoot, String candidateId) {
        Path candidateDir = isolationRoot.resolve(candidateId);
        copyTree(baselineRepoDir, candidateDir, false, false);
        git.init(candidateDir);
        git.commit(candidateDir, "candidate baseline", "EVO-Code", "evo@evo-code.local");
        return candidateDir;
    }

    /**
     * Builds a descendant candidate workspace: the original baseline Git history is copied
     * (so diffs and integration remain relative to the protected baseline), then the parent
     * candidate's complete working tree (including deletions) is overlaid. This gives the
     * descendant real inherited artifacts while preserving the original baseline ref for
     * safe integration and full-change diff evidence.
     */
    public Path isolateDescendant(Path baselineRepoDir, Path parentWorktree,
                                  Path isolationRoot, String candidateId) {
        if (parentWorktree == null || !Files.isDirectory(parentWorktree)) {
            throw new IllegalStateException("Parent candidate worktree unavailable: "
                    + parentWorktree);
        }
        Path candidateDir = isolationRoot.resolve(candidateId);
        // Copy baseline including .git; each candidate gets an independent copy of metadata.
        copyTree(baselineRepoDir, candidateDir, true, false);
        // Remove baseline working files deleted by the parent so inheritance is exact.
        try (var baselineStream = Files.walk(baselineRepoDir)) {
            for (Path path : baselineStream.toList()) {
                if (path.equals(baselineRepoDir)) {
                    continue;
                }
                Path relative = baselineRepoDir.relativize(path);
                if (relative.startsWith(".git")) {
                    continue;
                }
                Path parentPath = parentWorktree.resolve(relative);
                if (!Files.exists(parentPath)) {
                    Files.deleteIfExists(candidateDir.resolve(relative));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to inherit parent deletions into "
                    + candidateDir, e);
        }
        // Overlay parent working files (excluding git metadata and build output).
        copyTree(parentWorktree, candidateDir, false, true);
        return candidateDir;
    }

    private static void copyTree(Path source, Path target) {
        copyTree(source, target, false, false);
    }

    private static void copyTree(Path source, Path target, boolean includeGit,
                                 boolean skipBuildOutput) {
        try (var stream = Files.walk(source)) {
            for (Path path : stream.toList()) {
                if (path.equals(source)) {
                    continue;
                }
                Path relative = source.relativize(path);
                if (!includeGit && relative.startsWith(".git")) {
                    continue; // each candidate gets a fresh repository, never a shared one
                }
                if (skipBuildOutput && (relative.startsWith("target")
                        || relative.startsWith("build/"))) {
                    continue;
                }
                Path destination = target.resolve(relative);
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to isolate candidate into " + target, e);
        }
    }
}
