package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.ProviderException;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.EngineeringOutcome;
import eu.kalafatic.evocode.core.model.Handoff;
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
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.recovery.SessionRecoveryService;
import eu.kalafatic.evocode.persistence.service.SqliteHandoffService;
import eu.kalafatic.evocode.persistence.service.SqliteProcessService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteVerificationService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Workstream A lifecycle tests: implementation outcome is independent of orchestration
 * failure; successful changes are preserved and independently verified; failed
 * implementations are never accepted; finalization is idempotent; interruption preserves
 * changes.
 */
class LifecycleRecoveryTest {

    @TempDir
    Path temp;

    private static final String PASS_EVAL = "{\"verdict\":\"PASS\",\"findings\":\"verified\","
            + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}";
    private static final String FAIL_EVAL = "{\"verdict\":\"FAIL\",\"findings\":\"not correct\","
            + "\"confidence\":\"high\",\"recommendedAction\":\"fix\"}";
    private static final String WRITE_A = "{\"tool\":\"write_file\",\"arguments\":{"
            + "\"path\":\"project/src/A.java\",\"content\":\"public class A { int x = 1; }\"}}";
    private static final String ECHO = "{\"tool\":\"echo\",\"arguments\":{\"n\":1}}";

    private static final class ScriptProvider implements LlmProvider {
        private final List<String> script;
        private final boolean throwOnExhaustion;
        private int next;
        private final List<ChatRequest> requests = new ArrayList<>();

        ScriptProvider(boolean throwOnExhaustion, String... script) {
            this.script = List.of(script);
            this.throwOnExhaustion = throwOnExhaustion;
        }

        @Override public String providerId() { return "fake"; }
        @Override public String displayName() { return "Scripted"; }
        @Override public String baseUrl() { return "fake://scripted"; }
        @Override public boolean isLocal() { return true; }
        @Override public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("fake-model", "Fake", "fake", 32768, true));
        }
        @Override public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }
        @Override public ChatResponse complete(ChatRequest request) {
            requests.add(request);
            if (next >= script.size()) {
                if (throwOnExhaustion) {
                    throw new ProviderException("simulated provider failure",
                            ProviderException.Category.PROVIDER_UNAVAILABLE);
                }
                String last = script.isEmpty() ? "{\"final\":\"done\"}"
                        : script.get(script.size() - 1);
                return new ChatResponse(last, "stop", 1, 1);
            }
            String response = script.get(next++);
            if ("THROW".equals(response)) {
                throw new ProviderException("simulated provider failure",
                        ProviderException.Category.PROVIDER_UNAVAILABLE);
            }
            return new ChatResponse(response, "stop", 1, 1);
        }
    }

    private static final class EchoTool implements Tool {
        @Override public ToolDefinition definition() {
            return new ToolDefinition("echo", "echo", "{\"type\":\"object\","
                    + "\"properties\":{\"n\":{\"type\":\"integer\"}}}", true,
                    ToolScope.WORKSPACE);
        }
        @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            return ToolResult.ok("echo " + arguments.get("n"));
        }
    }

    private static final class SlowTool implements Tool {
        private final AtomicBoolean entered = new AtomicBoolean();
        @Override public ToolDefinition definition() {
            return new ToolDefinition("slow", "slow read-only wait",
                    "{\"type\":\"object\",\"properties\":{}}", true, ToolScope.WORKSPACE);
        }
        @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            entered.set(true);
            try {
                Thread.sleep(1200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.ok("slow done");
        }
    }

    private record Harness(SessionExecutor executor, SqliteSessionService sessions,
                           SqliteWorkspaceService workspaces, SqliteProcessService processes,
                           SqliteVerificationService verifications,
                           SqliteHandoffService handoffs, Workspace workspace, Path repoDir,
                           DefaultToolRegistry registry, ToolEngine toolEngine,
                           AgentEngine agentEngine, InMemoryEventBus bus,
                           RepositoryOperations ops, ScriptProvider provider) {
    }

    private Harness build(boolean throwOnExhaustion, String... script) throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");
        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("life.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        Workspace workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new WriteFileTool());
        registry.register(new EchoTool());
        registry.register(new SlowTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);
        SqliteProcessService processes = new SqliteProcessService(db);
        SqliteVerificationService verifications = new SqliteVerificationService(db);
        SqliteHandoffService handoffs = new SqliteHandoffService(db);
        ScriptProvider provider = new ScriptProvider(throwOnExhaustion, script);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine, registry,
                new ContextEngine(ops), sessions);
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine, loop,
                new ChangeManager(ops), bus);
        executor.setEvaluationEngine(new EvaluationEngine(providers, router));
        executor.setProcessSupplier(() -> processes);
        executor.setVerificationSupplier(() -> verifications);
        executor.setHandoffSupplier(() -> handoffs);
        return new Harness(executor, sessions, workspaces, processes, verifications, handoffs,
                workspace, repoDir, registry, toolEngine, agentEngine, bus, ops, provider);
    }

    private static String awaitState(SqliteSessionService sessions, String id,
                                     java.util.Set<SessionState> targets) throws Exception {
        for (int i = 0; i < 300; i++) {
            SessionState state = sessions.getSession(id).orElseThrow().getState();
            if (targets.contains(state)) {
                return state.name();
            }
            Thread.sleep(30);
        }
        return sessions.getSession(id).orElseThrow().getState().name();
    }

    @Test
    void correctImplementationPreservedWhenFinalizationLoopFails() throws Exception {
        Harness h = build(false, WRITE_A, ECHO, ECHO, ECHO, ECHO, ECHO, ECHO, PASS_EVAL);
        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "recover-loop", h.workspace().id(), "fake", "fake-model", null, null));
        h.executor().submit(session.getId(), "implement A.java");

        assertEquals(SessionState.WAITING_FOR_APPROVAL.name(),
                awaitState(h.sessions(), session.getId(),
                        java.util.Set.of(SessionState.WAITING_FOR_APPROVAL,
                                SessionState.FAILED, SessionState.COMPLETED)),
                "orchestration loop failure with verified changes must not be FAILED");
        var stored = h.sessions().getSession(session.getId()).orElseThrow();
        assertEquals(EngineeringOutcome.ACCEPTED, stored.getEngineeringOutcome());
        assertTrue(Files.exists(h.repoDir().resolve("src/A.java")),
                "applied implementation must be preserved");
        assertTrue(h.handoffs().latest(session.getId()).isPresent(),
                "durable handoff must preserve recovered work");
        assertTrue(h.sessions().listMessages(session.getId()).stream()
                        .anyMatch(m -> m.content() != null && m.content().contains("[RECOVERY]")),
                "recovery must be auditable");
    }

    @Test
    void providerExceptionAfterImplementationPreservesChangesForVerification()
            throws Exception {
        Harness h = build(true, WRITE_A, "THROW");
        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "provider-error", h.workspace().id(), "fake", "fake-model", null, null));
        h.executor().submit(session.getId(), "implement A.java");

        String state = awaitState(h.sessions(), session.getId(),
                java.util.Set.of(SessionState.WAITING_FOR_APPROVAL, SessionState.FAILED,
                        SessionState.COMPLETED));
        assertEquals(SessionState.WAITING_FOR_APPROVAL.name(), state);
        var stored = h.sessions().getSession(session.getId()).orElseThrow();
        assertEquals(EngineeringOutcome.IMPLEMENTATION_COMPLETED,
                stored.getEngineeringOutcome(),
                "provider failure must not erase applied implementation");
        assertTrue(Files.exists(h.repoDir().resolve("src/A.java")));
    }

    @Test
    void failedImplementationIsNeverAcceptedThroughRecovery() throws Exception {
        Harness h = build(false, WRITE_A, ECHO, ECHO, ECHO, ECHO, ECHO, ECHO, FAIL_EVAL);
        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "rejected", h.workspace().id(), "fake", "fake-model", null, null));
        h.executor().submit(session.getId(), "implement A.java");

        assertEquals(SessionState.FAILED.name(), awaitState(h.sessions(), session.getId(),
                java.util.Set.of(SessionState.FAILED, SessionState.COMPLETED,
                        SessionState.WAITING_FOR_APPROVAL)));
        var stored = h.sessions().getSession(session.getId()).orElseThrow();
        assertEquals(EngineeringOutcome.REJECTED, stored.getEngineeringOutcome());
        assertFalse(stored.getEngineeringOutcome() == EngineeringOutcome.ACCEPTED);
    }

    @Test
    void failureWithNoChangesIsImplementationFailed() throws Exception {
        Harness h = build(false, ECHO, ECHO, ECHO, ECHO, ECHO, ECHO);
        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "no-change", h.workspace().id(), "fake", "fake-model", null, null));
        h.executor().submit(session.getId(), "do nothing useful");
        assertEquals(SessionState.FAILED.name(), awaitState(h.sessions(), session.getId(),
                java.util.Set.of(SessionState.FAILED, SessionState.COMPLETED,
                        SessionState.WAITING_FOR_APPROVAL)));
        assertEquals(EngineeringOutcome.IMPLEMENTATION_FAILED,
                h.sessions().getSession(session.getId()).orElseThrow().getEngineeringOutcome());
    }

    @Test
    void repeatedFinalizationIsIdempotentAndDoesNotDuplicateCompletion() throws Exception {
        Harness h = build(false, "{\"final\":\"done\"}", PASS_EVAL);
        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "idempotent", h.workspace().id(), "fake", "fake-model", null, null));
        h.executor().submit(session.getId(), "answer only");
        assertEquals(SessionState.COMPLETED.name(), awaitState(h.sessions(), session.getId(),
                java.util.Set.of(SessionState.COMPLETED, SessionState.FAILED)));
        int completions = (int) h.sessions().listMessages(session.getId()).stream()
                .filter(m -> m.content() != null && m.content().startsWith("Completed:"))
                .count();
        assertEquals(1, completions);
        // Repeated completion evaluation is idempotent.
        h.sessions().evaluateCompletion(session.getId());
        h.sessions().evaluateCompletion(session.getId());
        assertEquals(SessionState.COMPLETED,
                h.sessions().getSession(session.getId()).orElseThrow().getState());
        assertEquals(1, h.sessions().listMessages(session.getId()).stream()
                .filter(m -> m.content() != null && m.content().startsWith("Completed:"))
                .count());
        assertEquals(EngineeringOutcome.ACCEPTED,
                h.sessions().getSession(session.getId()).orElseThrow().getEngineeringOutcome());
    }

    @Test
    void cancellationAfterSuccessfulWritePreservesChanges() throws Exception {
        Harness h = build(false, WRITE_A, "{\"tool\":\"slow\",\"arguments\":{}}");
        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "cancelled", h.workspace().id(), "fake", "fake-model", null, null));
        h.executor().submit(session.getId(), "write A then wait");
        // Wait until the write occurred and the slow tool is running, then cancel.
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline
                && !Files.exists(h.repoDir().resolve("src/A.java"))) {
            Thread.sleep(30);
        }
        h.executor().cancel(session.getId());
        assertEquals(SessionState.CANCELLED.name(), awaitState(h.sessions(), session.getId(),
                java.util.Set.of(SessionState.CANCELLED, SessionState.FAILED,
                        SessionState.COMPLETED, SessionState.WAITING_FOR_APPROVAL)));
        var stored = h.sessions().getSession(session.getId()).orElseThrow();
        assertEquals(EngineeringOutcome.IMPLEMENTATION_COMPLETED,
                stored.getEngineeringOutcome(),
                "interruption must preserve the implementation outcome");
        assertTrue(Files.exists(h.repoDir().resolve("src/A.java")));
        assertTrue(h.handoffs().latest(session.getId()).isPresent());
    }

    @Test
    void restartWithHandoffPreservesImplementationOutcomeAsCompletedNotFailed()
            throws Exception {
        Harness h = build(false);
        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "restart", h.workspace().id(), "fake", "fake-model", null, null));
        h.sessions().transition(session.getId(), SessionState.RUNNING);
        h.sessions().updateMetadata(session.getId(),
                Map.of(EngineeringOutcome.KEY, EngineeringOutcome.IN_PROGRESS.name()));
        h.handoffs().record(new Handoff(UUID.randomUUID().toString(), session.getId(), null,
                null, "implement A.java", null, "wrote A.java", null, null, "src/A.java",
                null, null, "verify", Instant.now()));
        new SessionRecoveryService(h.sessions(), h.workspaces(), h.handoffs(),
                h.processes()).recover();
        var stored = h.sessions().getSession(session.getId()).orElseThrow();
        assertEquals(SessionState.SUSPENDED, stored.getState());
        assertEquals(EngineeringOutcome.IMPLEMENTATION_COMPLETED,
                stored.getEngineeringOutcome());
    }
}
