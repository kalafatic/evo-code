package eu.kalafatic.evocode.harness.tools;

import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.service.BuildResultService;
import eu.kalafatic.evocode.harness.process.ExecutionService;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Build verification of a repository using its detected build technology
 * (Maven wrapper, Maven, Gradle wrapper, Gradle). Executed inside the repository working
 * directory with a bounded timeout via the shared {@link ExecutionService}.
 *
 * <p>The default Maven goal is {@code verify} (not {@code clean}), so a default build
 * genuinely compiles and verifies the project; {@code clean} is used only when explicitly
 * requested. A build reports success only when the underlying command exited 0, and the
 * result is persisted as verification evidence through the {@link BuildResultService}.</p>
 */
public final class BuildTool implements Tool {

    private static final int DEFAULT_TIMEOUT_SECONDS = 900;
    private static final int TAIL_CHARS = 4000;

    private final ExecutionService executions;
    private final Supplier<BuildResultService> buildResults;

    public BuildTool() {
        this(new ExecutionService(), () -> null);
    }

    public BuildTool(ExecutionService executions) {
        this(executions, () -> null);
    }

    public BuildTool(ExecutionService executions,
                     Supplier<BuildResultService> buildResults) {
        this.executions = executions;
        this.buildResults = buildResults == null ? () -> null : buildResults;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("run_build",
                "Build a workspace repository with its detected build technology (Maven/"
                        + "Gradle wrapper preferred) and report success or failure with log output.",
                "{\"type\":\"object\",\"properties\":{\"repository\":{\"type\":\"string\"},"
                        + "\"goal\":{\"type\":\"string\",\"description\":\"build goal, default 'verify' for Maven, 'build' for Gradle\"}},"
                        + "\"required\":[\"repository\"]}",
                false, ToolScope.REPOSITORY);
    }

    @Override
    public boolean supportsCancellation() {
        return true;
    }

    @Override
    public boolean supportsReadOnlyExecution() {
        return true;
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        String repoName = ToolArgs.string(arguments, "repository", null);
        if (repoName == null) {
            return ToolResult.failure("Argument 'repository' is required");
        }
        RepositoryRef repository = GitStatusTool.findRepository(context, repoName);
        if (repository == null) {
            return ToolResult.failure("Unknown repository: " + repoName);
        }
        Path repoDir = context.repositories().resolveDir(context.workspace(), repository);
        String customGoal = ToolArgs.string(arguments, "goal", "");
        List<String> command = detectBuildCommand(repoDir, customGoal);
        if (command == null) {
            return ToolResult.failure("No supported build technology detected in " + repoName
                    + " (looked for mvnw, pom.xml, gradlew, build.gradle)");
        }

        context.log("run_build: " + String.join(" ", command) + " (" + repoName + ")");
        try {
            List<Path> writableOutputs = context.readOnly()
                    ? buildOutputDirectories(repoDir) : List.of();
            ExecutionService.Execution execution = executions.start(
                    new ExecutionService.ExecutionSpec(
                            command, repoDir, Map.of(), DEFAULT_TIMEOUT_SECONDS,
                            context.session().getId(),
                            context.agentRunId(),
                            context.toolCallId(),
                            "run_build: " + repoName,
                            context.cancellationRequested(),
                            context.workspaceRoot(),
                            context.readOnly()), writableOutputs);
            ExecutionService.AwaitResult result = execution.await();
            String out = execution.output();
            recordResult(context, repository, command, repoDir, result, out,
                    execution.startedAt());
            if (result.timedOut()) {
                return ToolResult.failure("Build timed out after " + DEFAULT_TIMEOUT_SECONDS
                        + "s in " + repoName);
            }
            if (result.cancelled()) {
                return ToolResult.failure("Build cancelled in " + repoName);
            }
            if (result.exitCode() != 0) {
                return ToolResult.failure("Build FAILED in " + repoName + " (exit "
                        + result.exitCode() + ")\n" + out);
            }
            return ToolResult.ok("Build SUCCESS in " + repoName + "\n" + tail(out, TAIL_CHARS));
        } catch (IOException e) {
            return ToolResult.failure("Failed to start build: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.failure("Build interrupted in " + repoName);
        }
    }

    /** Persists the build result as verification evidence (best-effort). */
    private void recordResult(ToolContext context, RepositoryRef repository,
                              List<String> command, Path repoDir,
                              ExecutionService.AwaitResult result, String output,
                              Instant startedAt) {
        BuildResultService service = buildResults.get();
        if (service == null) {
            return;
        }
        try {
            service.record(new BuildResult(
                    UUID.randomUUID().toString(),
                    context.session().getId(),
                    repository.id(),
                    context.agentRunId(),
                    null,
                    BuildResult.KIND_BUILD,
                    String.join(" ", command),
                    repoDir.toString(),
                    result.timedOut() ? BuildResult.OUTCOME_TIMED_OUT
                            : result.cancelled() ? BuildResult.OUTCOME_CANCELLED
                            : result.exitCode() == 0 ? BuildResult.OUTCOME_SUCCESS
                            : BuildResult.OUTCOME_FAILED,
                    result.exitCode(),
                    null, null, null,
                    tail(output, TAIL_CHARS),
                    startedAt,
                    Instant.now()));
        } catch (RuntimeException e) {
            // persistence is best-effort; never fail a build for an audit write
        }
    }


    /**
     * Build output directories that read-only verification roles may write while running
     * builds/tests. Only known build artifact directories ({@code target}, {@code build},
     * {@code .gradle}) are created/returned; source and test files remain read-only under
     * OS isolation.
     */
    static List<Path> buildOutputDirectories(Path repoDir) {
        List<Path> dirs = new ArrayList<>();
        if (repoDir == null) {
            return dirs;
        }
        try (java.util.stream.Stream<Path> paths = Files.walk(repoDir, 4)) {
            List<Path> candidates = paths
                    .filter(Files::isDirectory)
                    .filter(path -> {
                        Path rel = repoDir.relativize(path);
                        for (Path part : rel) {
                            String name = part.toString();
                            if (name.equals(".git") || name.equals("target")
                                    || name.equals("build") || name.equals(".gradle")
                                    || name.equals("node_modules")) {
                                return false;
                            }
                        }
                        return true;
                    })
                    .toList();
            for (Path dir : candidates) {
                try {
                    if (Files.exists(dir.resolve("pom.xml"))) {
                        Path target = dir.resolve("target");
                        Files.createDirectories(target);
                        dirs.add(target);
                    }
                    if (Files.exists(dir.resolve("build.gradle"))
                            || Files.exists(dir.resolve("build.gradle.kts"))) {
                        Path build = dir.resolve("build");
                        Path gradle = dir.resolve(".gradle");
                        Files.createDirectories(build);
                        Files.createDirectories(gradle);
                        dirs.add(build);
                        dirs.add(gradle);
                    }
                } catch (IOException ignored) {
                    // best effort; sandbox rules only include directories that exist
                }
            }
        } catch (IOException ignored) {
            // best effort
        }
        return dirs;
    }

    private static List<String> detectBuildCommand(Path repoDir, String customGoal) {
        if (Files.isExecutable(repoDir.resolve("build.sh"))) {
            return List.of("./build.sh");
        }
        if (Files.isExecutable(repoDir.resolve("mvnw"))) {
            return List.of("./mvnw", "-B",
                    customGoal.isBlank() ? "verify" : customGoal);
        }
        if (Files.exists(repoDir.resolve("pom.xml"))) {
            return List.of("mvn", "-B",
                    customGoal.isBlank() ? "verify" : customGoal);
        }
        if (Files.isExecutable(repoDir.resolve("gradlew"))) {
            return List.of("./gradlew", customGoal.isBlank() ? "build" : customGoal);
        }
        if (Files.exists(repoDir.resolve("build.gradle"))
                || Files.exists(repoDir.resolve("build.gradle.kts"))) {
            return List.of("gradle", customGoal.isBlank() ? "build" : customGoal);
        }
        return null;
    }

    private static String tail(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return "...\n" + text.substring(text.length() - maxChars);
    }
}
