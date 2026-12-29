package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bounded tool-loop detection: equivalent repeated calls without progress are warned
 * and then terminated with a clear reason, legitimate same-tool repetition with
 * different arguments continues, and per-task tool-call budgets are enforced.
 */
class ToolLoopDetectionTest {

    @TempDir
    Path temp;

    /** Read-only test tool with observable invocations. */
    private static final class EchoTool implements Tool {
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("echo", "echo argument",
                    "{\"type\":\"object\",\"properties\":{\"n\":{\"type\":\"integer\"}}}",
                    true, ToolScope.WORKSPACE);
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            calls.incrementAndGet();
            return ToolResult.ok("call " + arguments.get("n"));
        }
    }

    private record Setup(SqliteSessionService sessions, SqliteWorkspaceService workspaces,
                         Workspace workspace, RepositoryOperations ops,
                         DefaultProviderRegistry providers, ToolEngine toolEngine,
                         EchoTool echoTool) {
    }

    private Setup setUp() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("loop.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        Workspace workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);

        EchoTool echoTool = new EchoTool();
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(echoTool);
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        return new Setup(sessions, workspaces, workspace, ops, providers, toolEngine,
                echoTool);
    }

    private ToolCallingAgentLoop loop(Setup s) {
        var registry = new DefaultToolRegistry();
        registry.register(s.echoTool());
        return new ToolCallingAgentLoop(s.providers(), s.toolEngine(), registry,
                new ContextEngine(s.ops()), s.sessions());
    }

    private String session(Setup s) {
        var created = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "loop", s.workspace().id(), null, null, null, null));
        s.sessions().transition(created.getId(), SessionState.RUNNING);
        return created.getId();
    }

    @Test
    void repeatedEquivalentCallsAreWarnedThenTerminatedWithClearReason() throws Exception {
        Setup s = setUp();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"echo\",\"arguments\":{\"n\":1}}"));
        String sessionId = session(s);
        Map<String, Object> services = new HashMap<>();
        services.put("loopDetectionEnabled", true);
        services.put("loopMaxRepeats", 2);
        services.put("loopWindowSize", 4);

        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sessionId)
                        .orElseThrow(), "loop task", "fake", "fake-model", services,
                () -> false);

        assertFalse(outcome.success());
        assertTrue(outcome.error() != null && outcome.error().contains("Tool loop detected"),
                String.valueOf(outcome.error()));
        assertTrue(outcome.summary().contains("Tool loop detected"), outcome.summary());
        assertEquals(4, s.echoTool().calls.get(),
                "recovery warning then stop must bound repeated equivalent calls");
        assertTrue(s.sessions().listMessages(sessionId).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Repeated equivalent tool call")),
                "a recovery instruction must be recorded");
    }

    @Test
    void legitimateSameToolRepetitionWithDifferentArgumentsContinues() throws Exception {
        Setup s = setUp();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"echo\",\"arguments\":{\"n\":1}}",
                "{\"tool\":\"echo\",\"arguments\":{\"n\":2}}",
                "{\"tool\":\"echo\",\"arguments\":{\"n\":3}}",
                "{\"final\":\"all done\"}"));
        String sessionId = session(s);
        Map<String, Object> services = Map.of("loopMaxRepeats", 2, "loopWindowSize", 4);

        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sessionId)
                        .orElseThrow(), "legit repetition", "fake", "fake-model", services,
                () -> false);

        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertEquals("all done", outcome.summary());
        assertEquals(3, outcome.toolCalls());
        assertEquals(3, s.echoTool().calls.get());
    }

    @Test
    void perTaskToolCallBudgetProducesExplicitTermination() throws Exception {
        Setup s = setUp();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"echo\",\"arguments\":{\"n\":1}}",
                "{\"tool\":\"echo\",\"arguments\":{\"n\":2}}",
                "{\"tool\":\"echo\",\"arguments\":{\"n\":3}}",
                "{\"final\":\"too late\"}"));
        String sessionId = session(s);
        Map<String, Object> services = Map.of("maxToolCalls", 2);

        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sessionId)
                        .orElseThrow(), "budget", "fake", "fake-model", services,
                () -> false);

        assertFalse(outcome.success());
        assertTrue(outcome.summary().contains("Tool-call budget exhausted"),
                outcome.summary());
        assertTrue(outcome.error() != null
                && outcome.error().startsWith("TOOL_BUDGET_EXHAUSTED"), outcome.error());
        assertEquals(3, s.echoTool().calls.get());
    }

    @Test
    void loopDetectionCanBeDisabledExplicitly() throws Exception {
        Setup s = setUp();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"echo\",\"arguments\":{\"n\":1}}",
                "{\"final\":\"done after repeats\"}"));
        String sessionId = session(s);
        Map<String, Object> services = Map.of("loopDetectionEnabled", false,
                "maxIterations", 2);

        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sessionId)
                        .orElseThrow(), "disabled loop detection", "fake", "fake-model",
                services, () -> false);

        // With detection disabled the first repeated call is allowed, and the final
        // message on the next iteration completes the task.
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
    }
}
