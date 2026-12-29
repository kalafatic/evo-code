package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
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
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.events.EventLog;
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
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Process-level event continuity (Scenario J): process, strategy, decision, agent,
 * delegation and evaluation events are durably persisted and replayable after execution,
 * so clients can reconnect (SSE Last-Event-ID / /events?after=) without losing state.
 */
class ProcessEventsReplayTest {

    @TempDir
    Path temp;

    @Test
    void processEventsSurviveReconnection() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("pe.db"));
        new SchemaMigrationService(db).migrate();
        EventLog eventLog = new EventLog(db, bus);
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
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/A.java\","
                        + "\"content\":\"public class A {}\"}}",
                "{\"final\":\"wrote A.java\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"A present\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, contextEngine, sessions);
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine, loop,
                new ChangeManager(ops), bus);
        executor.setEvaluationEngine(new EvaluationEngine(providers, router));
        executor.setProcessSupplier(() -> new SqliteProcessService(db));
        executor.setHandoffSupplier(() -> new eu.kalafatic.evocode.persistence.service
                .SqliteHandoffService(db));

        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "events", workspace.id(), null, null, null, null));
        executor.submit(session.getId(), "Add class A.");

        for (int i = 0; i < 200; i++) {
            SessionState state = sessions.getSession(session.getId()).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                break;
            }
            Thread.sleep(50);
        }

        // The terminal state is written before the executor's finally block; wait for the
        // execution thread itself so the test never tears down the database under it.
        long deadline = System.currentTimeMillis() + 30_000;
        while (executor.isExecuting(session.getId())
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }

        // Durable replay: the process-intelligence events are all persisted and can be
        // re-read after a "reconnection" via cursor-based replay.
        var replay = eventLog.replay(session.getId(), 0, 500);
        Set<String> types = replay.stream()
                .map(EventLog.PersistedEvent::type).collect(Collectors.toSet());
        assertTrue(types.contains(EvoCodeEventType.AGENT_RUN_STARTED.name()), types.toString());
        assertTrue(types.contains(EvoCodeEventType.AGENT_RUN_COMPLETED.name()), types.toString());
        assertTrue(types.contains(EvoCodeEventType.DECISION_RECORDED.name()), types.toString());
        assertTrue(types.contains(EvoCodeEventType.EVALUATION_COMPLETED.name()), types.toString());
        assertTrue(types.contains(EvoCodeEventType.HANDOFF_RECORDED.name()), types.toString());
        assertTrue(types.contains(EvoCodeEventType.PROCESS_UPDATED.name()), types.toString());
        eventLog.close();
    }
}
