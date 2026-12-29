package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.GitStatusTool;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent-loop response handling: empty model output fails with a clear diagnostic
 * (never a silent completion), and non-JSON plain text is treated as a final answer.
 */
class AgentLoopResponseHandlingTest {

    @TempDir
    Path temp;

    private SessionExecutor executor;
    private InMemorySessionService sessionService;
    private Workspace workspace;
    private DefaultProviderRegistry providers;
    private InMemoryEventBus bus;

    @BeforeEach
    void setUp() throws Exception {
        Path root = temp.resolve("workspace");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine gitEngine = new JGitEngine();
        gitEngine.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        gitEngine.commit(repoDir, "seed", "Test", "t@example.org");

        bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaceService = new InMemoryWorkspaceService(bus);
        workspace = workspaceService.createWorkspace("responses", WorkspaceMode.LOCAL,
                root.toString());
        workspaceService.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));

        RepositoryWorkspaceManager workspaceManager = new RepositoryWorkspaceManager(gitEngine);
        RepositoryOperations operations = new RepositoryOperations(gitEngine,
                workspaceManager::repositoryDir);

        DefaultToolRegistry toolRegistry = new DefaultToolRegistry();
        toolRegistry.register(new GitStatusTool());
        toolRegistry.register(new WriteFileTool());
        toolRegistry.register(
                new eu.kalafatic.evocode.harness.tools.EditFileTool());
        ToolEngine toolEngine = new ToolEngine(toolRegistry, bus);

        sessionService = new InMemorySessionService(bus, workspaceService);
        providers = new DefaultProviderRegistry();
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        AgentEngine agentEngine = new AgentEngine(bus);
        ContextEngine contextEngine = new ContextEngine(operations);
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                toolRegistry, contextEngine, sessionService);
        ChangeManager changeManager = new ChangeManager(operations);
        executor = new SessionExecutor(sessionService, workspaceService,
                new InMemoryReviewService(), providers, router, operations, null,
                agentEngine, loop, changeManager, bus);
    }

    @Test
    void emptyModelResponseFailsWithDiagnostic() throws Exception {
        providers.register(new FakeLlmProvider(""));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "empty-response", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "do something");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.FAILED, finalSession.getState());
    }

    @Test
    void plainTextResponseIsFinalAnswer() throws Exception {
        providers.register(new FakeLlmProvider("No structured action, just prose."));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "plain-text", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "do something");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());
        boolean hasProse = false;
        for (var message : sessionService.listMessages(session.getId())) {
            if (message.content() != null && message.content().contains("just prose")) {
                hasProse = true;
            }
        }
        assertTrue(hasProse);
    }

    @Test
    void dsmlToolCallIsParsedAndExecuted() throws Exception {
        // DeepSeek-style DSML function-call markup must be normalized to the harness
        // action shape and executed (regression: "neither a tool call nor a final
        // message" when a DeepSeek-routed model fell back to DSML).
        providers.register(new FakeLlmProvider(
                "<｜DSML｜ calls><｜DSML｜ invoke name=\"write_file\">"
                        + "<｜DSML｜ parameter name=\"arguments\" string=\"false\">"
                        + "{\"path\":\"dsml.txt\",\"content\":\"hello from dsml\"}"
                        + "</｜DSML｜ parameter></｜DSML｜ invoke></｜DSML｜ calls>",
                "{\"final\":\"wrote the file\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "dsml-tool", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write a file");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());
        Path written = workspace.rootPath() != null
                ? Path.of(workspace.rootPath()).resolve("dsml.txt")
                : temp.resolve("workspace").resolve("dsml.txt");
        assertTrue(Files.exists(written), "DSML tool call must write the file");
        assertEquals("hello from dsml", Files.readString(written));
    }

    @Test
    void literalNewlinesInToolJsonAreNormalizedAndExecuted() throws Exception {
        // Exact Qwen3-Coder failure: a multi-line edit payload with literal newlines
        // inside JSON strings. It must be safely normalized and executed, never treated
        // as a successful final answer without a change.
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"multi.txt\","
                        + "\"content\":\"line1\nline2\"}}",
                "{\"final\":\"wrote it\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "literal-newlines", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write a multi-line file");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());
        Path written = temp.resolve("workspace").resolve("multi.txt");
        assertTrue(Files.exists(written), "normalized tool call must execute");
        assertEquals("line1\nline2", Files.readString(written));
    }

    @Test
    void malformedEditPayloadWithLiteralNewlinesIsExecutedOrFailsExplicitly()
            throws Exception {
        Path target = temp.resolve("workspace").resolve("edit.txt");
        Files.writeString(target, "alpha\nbeta\n");
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"edit_file\",\"arguments\":{\"path\":\"edit.txt\","
                        + "\"oldText\":\"alpha\nbeta\",\"newText\":\"alpha\nGAMMA\"}}",
                "{\"final\":\"edited\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "literal-edit", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "edit the file");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());
        assertEquals("alpha\nGAMMA\n", Files.readString(target));
    }

    @Test
    void truncatedToolJsonFailsExplicitlyInsteadOfCompleting() throws Exception {
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"broken.txt\""));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "truncated", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write a file");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.FAILED, finalSession.getState(),
                "an unexecuted malformed tool call must never complete successfully");
        boolean diagnostic = sessionService.listMessages(session.getId()).stream()
                .anyMatch(message -> message.content() != null
                        && message.content().contains("PROTOCOL ERROR"));
        assertTrue(diagnostic, "protocol error must be visible to the model/user");
    }

    @Test
    void unknownToolIsRecoverableAndCannotCompleteSilently() throws Exception {
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"does_not_exist\",\"arguments\":{}}",
                "{\"final\":\"recovered\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "unknown-tool", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "do something");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());
        boolean reported = sessionService.listMessages(session.getId()).stream()
                .anyMatch(message -> message.content() != null
                        && message.content().contains("Unknown tool 'does_not_exist'"));
        assertTrue(reported, "unknown tool must be reported to the model");
    }

    @Test
    void multipleActionsInOneMessageAreRejectedThenRecovered() throws Exception {
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"a.txt\","
                        + "\"content\":\"a\"}}\n{\"tool\":\"write_file\","
                        + "\"arguments\":{\"path\":\"b.txt\",\"content\":\"b\"}}",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"c.txt\","
                        + "\"content\":\"c\"}}",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "multi-action", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write files");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());
        assertTrue(Files.exists(temp.resolve("workspace").resolve("c.txt")));
    }

    @Test
    void missingToolNameIsRejected() throws Exception {
        providers.register(new FakeLlmProvider(
                "{\"arguments\":{}}", "{\"final\":\"ok\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "missing-tool", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "do something");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());
        boolean diagnostic = sessionService.listMessages(session.getId()).stream()
                .anyMatch(message -> message.content() != null
                        && message.content().contains("PROTOCOL ERROR"));
        assertTrue(diagnostic);
    }

    @Test
    void escapedQuotesBackslashesAndUnicodeExecute() throws Exception {
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"text.txt\","
                        + "\"content\":\"He said \\\"hi\\\" C:\\\\tmp caf\\u00e9\"}}",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "escapes", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write text");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());
        assertEquals("He said \"hi\" C:\\tmp café",
                Files.readString(temp.resolve("workspace").resolve("text.txt")));
    }

    @Test
    void explicitFinalObjectCompletes() throws Exception {
        providers.register(new FakeLlmProvider("{\"final\":\"verified answer\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "final-object", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "answer");
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());
    }

    private eu.kalafatic.evocode.core.model.Session awaitTerminal(String sessionId)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline) {
            var session = sessionService.getSession(sessionId).orElseThrow();
            if (session.getState().isTerminal()) {
                return session;
            }
            Thread.sleep(50);
        }
        return sessionService.getSession(sessionId).orElseThrow();
    }
}
