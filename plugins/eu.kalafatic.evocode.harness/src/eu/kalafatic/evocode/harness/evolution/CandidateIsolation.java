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
        copyTree(baselineRepoDir, candidateDir);
        git.init(candidateDir);
        git.commit(candidateDir, "candidate baseline", "EVO-Code", "evo@evo-code.local");
        return candidateDir;
    }

    private static void copyTree(Path source, Path target) {
        try (var stream = Files.walk(source)) {
            for (Path path : stream.toList()) {
                if (path.equals(source)) {
                    continue;
                }
                Path relative = source.relativize(path);
                if (relative.startsWith(".git")) {
                    continue; // each candidate gets a fresh repository, never a shared one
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
