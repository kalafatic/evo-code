package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.Handoff;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Strategy;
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
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.recovery.SessionRecoveryService;
import eu.kalafatic.evocode.persistence.service.SqliteHandoffService;
import eu.kalafatic.evocode.persistence.service.SqliteProcessService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import eu.kalafatic.evocode.tests.harness.FakeLlmProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Crash recovery end-to-end (Scenario H): an active task persists a durable handoff, the
 * runtime "restarts" (recovery pass + a fresh executor), the same session is resumed from its
 * handoff, completed work is not duplicated, and the task completes.
 */
class CrashRecoveryTest {

    @TempDir
    Path temp;

    private record Harness(SqliteSessionService sessions, SqliteWorkspaceService workspaces,
                           SqliteProcessService processes, SqliteHandoffService handoffs,
                           RepositoryOperations ops, DefaultToolRegistry registry,
                           ToolEngine toolEngine, AgentEngine agentEngine,
                           Workspace workspace, Path repoDir, InMemoryEventBus bus) {
    }

    private Harness build() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("crash.db"));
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

        SqliteProcessService processes = new SqliteProcessService(db);
        SqliteHandoffService handoffs = new SqliteHandoffService(db);
        return new Harness(sessions, workspaces, processes, handoffs, ops, registry,
                toolEngine, agentEngine, workspace, repoDir, bus);
    }

    private SessionExecutor executor(Harness h, FakeLlmProvider provider) {
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, h.toolEngine(),
                h.registry(), new ContextEngine(h.ops()), h.sessions());
        SessionExecutor executor = new SessionExecutor(h.sessions(), h.workspaces(),
                new InMemoryReviewService(), providers, router, h.ops(), null,
                h.agentEngine(), loop, new ChangeManager(h.ops()), h.bus());
        executor.setEvaluationEngine(new EvaluationEngine(providers, router));
        executor.setProcessSupplier(() -> h.processes());
        executor.setHandoffSupplier(() -> h.handoffs());
        return executor;
    }

    @Test
    void interruptedTaskResumesAfterRestartWithoutDuplicatingWork() throws Exception {
        Harness h = build();

        // 1. An active task: session RUNNING, first agent run already checkpointed a handoff
        //    before the runtime crashed (session left RUNNING).
        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "crash", h.workspace().id(), null, null, null, null));
        String sessionId = session.getId();
        h.sessions().transition(sessionId, SessionState.RUNNING);
        h.handoffs().record(new Handoff(UUID.randomUUID().toString(), sessionId, null, null,
                "Add a greet() method to Greeter.", null,
                "Created Greeter class.", "Add greet() method and verify.",
                null, "src/Greeter.java", null, null, "add greet()", Instant.now()));

        // 2. Restart: the recovery pass reconciles the RUNNING session against its handoff.
        new SessionRecoveryService(h.sessions(), h.workspaces(), h.handoffs(), h.processes())
                .recover();
        assertEquals(SessionState.SUSPENDED, h.sessions().getSession(sessionId).orElseThrow()
                .getState(), "a RUNNING session with a handoff must become resumable");

        // 3. A fresh executor (restarted runtime) resumes the same session from the handoff.
        SessionExecutor restarted = executor(h, new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"Added greet() method.\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"greet() present\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}"));
        restarted.resume(sessionId);

        for (int i = 0; i < 200; i++) {
            SessionState state = h.sessions().getSession(sessionId).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                break;
            }
            Thread.sleep(50);
        }

        assertEquals(SessionState.WAITING_FOR_APPROVAL, h.sessions().getSession(sessionId)
                .orElseThrow().getState());
        assertTrue(Files.readString(h.repoDir().resolve("src/Greeter.java"))
                .contains("greet()"));

        // Same session resumed (never a new one), as a continuation strategy.
        var process = h.processes().getProcess(sessionId).orElseThrow();
        assertTrue(h.processes().strategiesOf(process.id()).stream()
                        .anyMatch(st -> st.name().equals("Resume from handoff")
                                && st.status().equals(Strategy.COMPLETED)),
                h.processes().strategiesOf(process.id()).toString());
        // Completed work is documented so it is not duplicated.
        assertTrue(h.sessions().listMessages(sessionId).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Resuming from durable handoff")
                                && m.content().contains("Created Greeter class.")),
                "resume must document completed work to prevent duplicate execution");
    }
}
