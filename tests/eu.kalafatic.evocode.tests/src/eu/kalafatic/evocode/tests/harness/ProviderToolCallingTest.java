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
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Provider-independent tool calling and empty-response retry through the native agent
 * loop, using a deterministic calculator tool.
 */
class ProviderToolCallingTest {

    @TempDir
    Path temp;

    private SessionExecutor executor;
    private InMemorySessionService sessionService;
    private Workspace workspace;
    private DefaultProviderRegistry providers;
    private ToolEngine toolEngine;
    private FakeLlmProvider provider;

    @BeforeEach
    void setUp() throws Exception {
        Path root = temp.resolve("workspace");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine gitEngine = new JGitEngine();
        gitEngine.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        gitEngine.commit(repoDir, "seed", "Test", "t@example.org");

        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaceService = new InMemoryWorkspaceService(bus);
        workspace = workspaceService.createWorkspace("tools", WorkspaceMode.LOCAL,
                root.toString());
        workspaceService.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));

        RepositoryWorkspaceManager workspaceManager = new RepositoryWorkspaceManager(gitEngine);
        RepositoryOperations operations = new RepositoryOperations(gitEngine,
                workspaceManager::repositoryDir);

        DefaultToolRegistry toolRegistry = new DefaultToolRegistry();
        toolRegistry.register(new CalculatorTool());
        toolEngine = new ToolEngine(toolRegistry, bus);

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
    void calculatorToolIsRequestedExecutedAndResultReturned() throws Exception {
        provider = new FakeLlmProvider(
                "{\"tool\":\"calculator\",\"arguments\":{\"a\":125,\"b\":37}}",
                "{\"final\":\"The product is 4625\"}");
        providers.register(provider);
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "calc", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "Compute 125 * 37 using the calculator tool.");

        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());

        var calls = toolEngine.callsOf(session.getId());
        assertEquals(1, calls.size(), "exactly one calculator invocation");
        assertEquals("calculator", calls.get(0).toolName());
        assertEquals("COMPLETED", calls.get(0).state().name());

        // The tool result must have been returned to the model for the final answer.
        boolean resultReturned = provider.requests().stream().anyMatch(request ->
                request.messages().stream().anyMatch(message ->
                        message.content().contains("4625")
                                && message.content().contains("calculator")));
        assertTrue(resultReturned, "tool result must be fed back to the model");
    }

    @Test
    void emptyFirstPassIsRetriedOnceAndRecovers() throws Exception {
        provider = new FakeLlmProvider("", "{\"final\":\"recovered\"}");
        providers.register(provider);
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "empty-retry", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "do something");

        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertEquals(2, provider.requests().size(),
                "one empty pass must be retried exactly once");
    }

    private eu.kalafatic.evocode.core.model.Session awaitTerminal(String sessionId)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            var session = sessionService.getSession(sessionId).orElseThrow();
            if (session.getState().isTerminal()
                    || session.getState() == SessionState.WAITING_FOR_APPROVAL) {
                return session;
            }
            Thread.sleep(40);
        }
        return sessionService.getSession(sessionId).orElseThrow();
    }

    /** Deterministic calculator tool (test-only; not a production capability). */
    static final class CalculatorTool implements Tool {
        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("calculator", "Multiply two integers.",
                    "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"integer\"},"
                            + "\"b\":{\"type\":\"integer\"}},\"required\":[\"a\",\"b\"]}",
                    true, ToolScope.SYSTEM);
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            Object a = arguments.get("a");
            Object b = arguments.get("b");
            long product = ((Number) a).longValue() * ((Number) b).longValue();
            return ToolResult.ok("{\"output\":\"" + product + "\"}");
        }
    }
}
