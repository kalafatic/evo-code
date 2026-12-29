package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Strategy;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.VerificationService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The critical correctness requirement: an INCONCLUSIVE evaluation must never become a
 * successful COMPLETED process. With changes it must wait for a human decision (with a
 * PENDING — not fabricated "verified" — verification); with no changes it must fail.
 */
class InconclusiveCompletionTest {

    @TempDir
    Path temp;

    private record Harness(SessionExecutor executor, SqliteSessionService sessions,
                            String workspaceId, SqliteProcessService processes,
                            SqliteVerificationService verifications) {
    }

    private Harness build(FakeLlmProvider provider) throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("proc.db"));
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
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);
        ContextEngine contextEngine = new ContextEngine(ops);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, contextEngine, sessions);
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine, loop,
                new ChangeManager(ops), bus);
        executor.setEvaluationEngine(new EvaluationEngine(providers, router));

        SqliteProcessService processes = new SqliteProcessService(db);
        SqliteVerificationService verifications = new SqliteVerificationService(db);
        executor.setProcessSupplier(() -> processes);
        executor.setVerificationSupplier(() -> verifications);
        executor.setMaxReworkCycles(1);
        return new Harness(executor, sessions, workspace.id(), processes, verifications);
    }

    @Test
    void inconclusiveWithChangesWaitsForApprovalWithPendingVerification() throws Exception {
        Harness h = build(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/X.java\","
                        + "\"content\":\"public class X {}\"}}",
                "{\"final\":\"wrote X.java\"}",
                "{\"verdict\":\"INCONCLUSIVE\",\"findings\":\"insufficient evidence\","
                        + "\"confidence\":\"low\",\"recommendedAction\":\"collect more evidence\"}"));

        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "inconclusive", h.workspaceId(), null, null, null, null));
        h.executor().submit(session.getId(), "write X.java");

        assertEquals(SessionState.WAITING_FOR_APPROVAL, awaitTerminal(h.sessions(),
                session.getId()));

        // Not a fabricated success: the strategy is failed and the verification pending.
        var process = h.processes().getProcess(session.getId()).orElseThrow();
        var strategies = h.processes().strategiesOf(process.id());
        assertEquals(1, strategies.size());
        assertEquals(Strategy.FAILED, strategies.get(0).status());

        var verifications = h.verifications().listBySession(session.getId());
        assertEquals(1, verifications.size());
        assertEquals(VerificationService.Verdict.PENDING, verifications.get(0).verdict());
    }

    @Test
    void inconclusiveWithNoChangesFailsRatherThanCompletes() throws Exception {
        Harness h = build(new FakeLlmProvider(
                "{\"final\":\"nothing to do\"}",
                "{\"verdict\":\"INCONCLUSIVE\",\"findings\":\"no evidence\","
                        + "\"confidence\":\"low\",\"recommendedAction\":\"collect evidence\"}"));

        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "empty", h.workspaceId(), null, null, null, null));
        h.executor().submit(session.getId(), "assess nothing");

        assertEquals(SessionState.FAILED, awaitTerminal(h.sessions(), session.getId()));
        assertTrue(h.verifications().listBySession(session.getId()).isEmpty());
    }

    private SessionState awaitTerminal(SqliteSessionService sessions, String id)
            throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            SessionState state = sessions.getSession(id).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                return state;
            }
            Thread.sleep(50);
        }
        return sessions.getSession(id).orElseThrow().getState();
    }
}
