package eu.kalafatic.dcode.harness.tools;

import eu.kalafatic.dcode.core.model.BuildResult;
import eu.kalafatic.dcode.core.model.RepositoryRef;
import eu.kalafatic.dcode.core.service.BuildResultService;
import eu.kalafatic.dcode.harness.process.ExecutionService;
import eu.kalafatic.dcode.harness.tool.Tool;
import eu.kalafatic.dcode.harness.tool.ToolContext;
import eu.kalafatic.dcode.harness.tool.ToolDefinition;
import eu.kalafatic.dcode.harness.tool.ToolResult;
import eu.kalafatic.dcode.harness.tool.ToolScope;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Test execution of a repository. Java projects use Maven {@code test}; other build
 * technologies fall back to the build tool's test task. Runs through the shared
 * {@link ExecutionService} so it is cancellable and its output is bounded. The result is
 * persisted as verification evidence through the {@link BuildResultService}.
 */
public final class TestTool implements Tool {

    private static final int DEFAULT_TIMEOUT_SECONDS = 900;
    private static final int TAIL_CHARS = 4000;

    private final ExecutionService executions;
    private final Supplier<BuildResultService> buildResults;

    public TestTool() {
        this(new ExecutionService(), () -> null);
    }

    public TestTool(ExecutionService executions) {
        this(executions, () -> null);
    }

    public TestTool(ExecutionService executions,
                    Supplier<BuildResultService> buildResults) {
        this.executions = executions;
        this.buildResults = buildResults == null ? () -> null : buildResults;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("run_tests",
                "Run the test suite of a workspace repository and report success or failure.",
                "{\"type\":\"object\",\"properties\":{\"repository\":{\"type\":\"string\"}},"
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
        List<String> command = detectTestCommand(repoDir);
        if (command == null) {
            return ToolResult.failure("No supported test technology detected in " + repoName);
        }

        context.log("run_tests: " + String.join(" ", command) + " (" + repoName + ")");
        try {
            ExecutionService.Execution execution = executions.start(
                    new ExecutionService.ExecutionSpec(
                            command, repoDir, Map.of(), DEFAULT_TIMEOUT_SECONDS,
                            context.session().getId(),
                            context.agentRunId(),
                            context.toolCallId(),
                            "run_tests: " + repoName,
                            context.cancellationRequested(),
                            context.workspaceRoot(),
                            context.readOnly()));
            ExecutionService.AwaitResult result = execution.await();
            String out = execution.output();
            recordResult(context, repository, command, repoDir, result, out,
                    execution.startedAt());
            if (result.timedOut()) {
                return ToolResult.failure("Tests timed out after " + DEFAULT_TIMEOUT_SECONDS
                        + "s in " + repoName);
            }
            if (result.cancelled()) {
                return ToolResult.failure("Tests cancelled in " + repoName);
            }
            if (result.exitCode() != 0) {
                return ToolResult.failure("Tests FAILED in " + repoName + " (exit "
                        + result.exitCode() + ")\n" + out);
            }
            return ToolResult.ok("Tests PASSED in " + repoName + "\n" + tail(out, TAIL_CHARS));
        } catch (IOException e) {
            return ToolResult.failure("Failed to start tests: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.failure("Tests interrupted in " + repoName);
        }
    }

    /** Persists the test result as verification evidence (best-effort). */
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
                    BuildResult.KIND_TEST,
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
            // persistence is best-effort; never fail a test run for an audit write
        }
    }

    private static List<String> detectTestCommand(Path repoDir) {
        // Explicit repository test script takes precedence: simple Java 25 projects can
        // ship a deterministic run-tests.sh without a build-tool wrapper.
        if (Files.isExecutable(repoDir.resolve("run-tests.sh"))) {
            return List.of("./run-tests.sh");
        }
        if (Files.isExecutable(repoDir.resolve("mvnw"))) {
            return List.of("./mvnw", "-B", "test");
        }
        if (Files.exists(repoDir.resolve("pom.xml"))) {
            return List.of("mvn", "-B", "test");
        }
        if (Files.isExecutable(repoDir.resolve("gradlew"))) {
            return List.of("./gradlew", "test");
        }
        if (Files.exists(repoDir.resolve("build.gradle"))
                || Files.exists(repoDir.resolve("build.gradle.kts"))) {
            return List.of("gradle", "test");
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
