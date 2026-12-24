package eu.kalafatic.dcode.tests.server;

import eu.kalafatic.dcode.config.model.ModelDefinition;
import eu.kalafatic.dcode.config.provider.ChatRequest;
import eu.kalafatic.dcode.config.provider.ChatResponse;
import eu.kalafatic.dcode.config.provider.ConnectionTestResult;
import eu.kalafatic.dcode.config.provider.LlmProvider;
import eu.kalafatic.dcode.config.provider.ProviderRegistry;
import eu.kalafatic.dcode.config.routing.DefaultModelRouter;
import eu.kalafatic.dcode.core.eto.EtoState;
import eu.kalafatic.dcode.core.eto.EtoTask;
import eu.kalafatic.dcode.core.eto.EtoWorkflow;
import eu.kalafatic.dcode.core.event.InMemoryEventBus;
import eu.kalafatic.dcode.core.model.Session;
import eu.kalafatic.dcode.core.model.SessionState;
import eu.kalafatic.dcode.core.model.Workspace;
import eu.kalafatic.dcode.core.model.WorkspaceMode;
import eu.kalafatic.dcode.harness.agent.AgentEngine;
import eu.kalafatic.dcode.harness.change.ChangeManager;
import eu.kalafatic.dcode.harness.change.InMemoryReviewService;
import eu.kalafatic.dcode.harness.context.ContextEngine;
import eu.kalafatic.dcode.harness.eto.EtoOrchestrator;
import eu.kalafatic.dcode.harness.eto.EtoResourceManager;
import eu.kalafatic.dcode.harness.eto.EtoTaskExecutor;
import eu.kalafatic.dcode.harness.eto.EtoVerificationRunner;
import eu.kalafatic.dcode.harness.eto.SessionEtoTaskExecutor;
import eu.kalafatic.dcode.harness.execution.SessionExecutor;
import eu.kalafatic.dcode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.dcode.harness.process.ExecutionService;
import eu.kalafatic.dcode.harness.session.InMemorySessionService;
import eu.kalafatic.dcode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.dcode.harness.tool.ToolEngine;
import eu.kalafatic.dcode.persistence.db.SchemaMigrationService;
import eu.kalafatic.dcode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.dcode.persistence.service.SqliteEtoWorkflowService;
import eu.kalafatic.dcode.repositories.git.JGitEngine;
import eu.kalafatic.dcode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.dcode.repositories.service.RepositoryOperations;
import eu.kalafatic.dcode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies ETO tasks execute through the existing SessionExecutor/agent runtime. */
class EtoSessionIntegrationTest {

    @TempDir
    Path temp;

    @Test
    void etoTaskExecutesThroughExistingSessionExecutorAndAgentLoop() throws Exception {
        Path dataDir = temp.resolve("data");
        Path root = temp.resolve("workspace");
        Files.createDirectories(dataDir);
        Files.createDirectories(root);
        Files.writeString(root.resolve("README.md"), "# ETO session integration\n");
        SqliteDatabaseManager db = new SqliteDatabaseManager(dataDir.resolve("dcode.db"));
        new SchemaMigrationService(db).migrate();
        SqliteEtoWorkflowService store = new SqliteEtoWorkflowService(db);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> { });
        InMemoryWorkspaceService workspaces = new InMemoryWorkspaceService(bus);
        Workspace workspace = workspaces.createWorkspace("eto-session", WorkspaceMode.LOCAL,
                root.toString());
        JGitEngine git = new JGitEngine();
        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        RepositoryOperations operations = new RepositoryOperations(git, wm::repositoryDir);
        InMemorySessionService sessions = new InMemorySessionService(bus, workspaces);
        DefaultToolRegistry toolRegistry = new DefaultToolRegistry();
        ToolEngine toolEngine = new ToolEngine(toolRegistry, bus);
        FakeProviders providers = new FakeProviders();
        ExecutionService executions = new ExecutionService();
        AgentEngine agentEngine = new AgentEngine(bus);
        ContextEngine contextEngine = new ContextEngine(operations);
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                toolRegistry, contextEngine, sessions);
        ChangeManager changes = new ChangeManager(operations, toolEngine);
        SessionExecutor executor = new SessionExecutor(() -> sessions, () -> workspaces,
                () -> new InMemoryReviewService(), providers, new DefaultModelRouter(),
                operations, null, agentEngine, loop, changes, bus);
        EtoResourceManager resources = new EtoResourceManager(store, () -> toolRegistry,
                () -> executions, dataDir, 900);
        EtoTaskExecutor taskExecutor = new SessionEtoTaskExecutor(() -> sessions,
                () -> executor, 30);
        EtoVerificationRunner verification = (wf, task, test, ws) ->
                new EtoVerificationRunner.VerificationResult("PASSED", true,
                        "session integration verified");
        EtoOrchestrator eto = new EtoOrchestrator(store, () -> workspaces, () -> sessions,
                () -> executor, bus, resources, taskExecutor, verification);
        EtoWorkflow wf = eto.createWorkflow("session-run", """
                Implement a verified greeting output.
                Acceptance criteria:
                - the agent runtime completed the implementation task
                """, workspace.id(), "fake", "fake-model", false);
        EtoWorkflow done = eto.run(wf.id(), 200);
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.blocker() + " / "
                + done.lastError());
        assertTrue(providers.lastPrompt.get() != null
                && providers.lastPrompt.get().contains("ETO ENGINEERING TASK"));
        assertFalse(done.sessionId().isBlank(), "workflow must reference the real session");
        Session session = sessions.getSession(done.sessionId()).orElseThrow();
        assertEquals(SessionState.COMPLETED, session.getState());
        assertTrue(sessions.listMessages(session.getId()).stream().anyMatch(m ->
                "ASSISTANT".equals(m.role().name())
                        && m.content().contains("eto-agent-completed")));
        assertTrue(eto.tasks(wf.id()).stream().anyMatch(t -> "COMPLETED".equals(t.status())));
        assertNotNull(done.report());
    }

    private static final class FakeProviders implements ProviderRegistry {
        final AtomicReference<String> lastPrompt = new AtomicReference<>();

        @Override public void register(LlmProvider provider) { }
        @Override public void unregister(String providerId) { }
        @Override public List<LlmProvider> providers() { return List.of(); }
        @Override public Optional<LlmProvider> find(String providerId) {
            return "fake".equals(providerId) ? Optional.of(provider()) : Optional.empty();
        }
        @Override public List<ModelDefinition> listModels(String providerId) {
            return List.of(new ModelDefinition("fake-model", "Fake", "fake", 32768, true, 0,
                    "", true, java.util.Set.of("completion", "tools")));
        }
        @Override public List<ModelDefinition> listAllModels() { return listModels("fake"); }
        @Override public ConnectionTestResult testConnection(String providerId) {
            return ConnectionTestResult.ok("fake");
        }
        @Override public ChatResponse complete(String providerId, ChatRequest request) {
            lastPrompt.set(request.messages().stream().map(m -> m.content())
                    .reduce("", (a, b) -> a + "\n" + b));
            return new ChatResponse("eto-agent-completed", "stop", 4, 3);
        }
        private LlmProvider provider() {
            return new LlmProvider() {
                @Override public String providerId() { return "fake"; }
                @Override public String displayName() { return "Fake"; }
                @Override public String baseUrl() { return "http://127.0.0.1:1"; }
                @Override public boolean isLocal() { return true; }
                @Override public List<ModelDefinition> listModels() { return FakeProviders.this.listModels("fake"); }
                @Override public ConnectionTestResult testConnection() { return ConnectionTestResult.ok("fake"); }
                @Override public ChatResponse complete(ChatRequest request) {
                    return FakeProviders.this.complete("fake", request);
                }
            };
        }
    }
}
