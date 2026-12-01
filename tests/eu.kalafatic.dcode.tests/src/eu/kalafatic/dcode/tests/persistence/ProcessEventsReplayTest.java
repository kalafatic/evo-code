package eu.kalafatic.dcode.tests.persistence;

import eu.kalafatic.dcode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.dcode.config.routing.DefaultModelRouter;
import eu.kalafatic.dcode.core.event.DCodeEventType;
import eu.kalafatic.dcode.core.event.InMemoryEventBus;
import eu.kalafatic.dcode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.dcode.core.model.RepositoryRef;
import eu.kalafatic.dcode.core.model.SessionState;
import eu.kalafatic.dcode.core.model.Workspace;
import eu.kalafatic.dcode.core.model.WorkspaceMode;
import eu.kalafatic.dcode.core.service.SessionService;
import eu.kalafatic.dcode.harness.agent.AgentEngine;
import eu.kalafatic.dcode.harness.change.ChangeManager;
import eu.kalafatic.dcode.harness.change.InMemoryReviewService;
import eu.kalafatic.dcode.harness.context.ContextEngine;
import eu.kalafatic.dcode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.dcode.harness.execution.SessionExecutor;
import eu.kalafatic.dcode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.dcode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.dcode.harness.tool.ToolEngine;
import eu.kalafatic.dcode.harness.tools.WriteFileTool;
import eu.kalafatic.dcode.persistence.db.SchemaMigrationService;
import eu.kalafatic.dcode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.dcode.persistence.events.EventLog;
import eu.kalafatic.dcode.persistence.service.SqliteProcessService;
import eu.kalafatic.dcode.persistence.service.SqliteSessionService;
import eu.kalafatic.dcode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.dcode.repositories.git.JGitEngine;
import eu.kalafatic.dcode.repositories.service.RepositoryOperations;
import eu.kalafatic.dcode.repositories.workspace.RepositoryWorkspaceManager;
import eu.kalafatic.dcode.tests.harness.FakeLlmProvider;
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
        executor.setHandoffSupplier(() -> new eu.kalafatic.dcode.persistence.service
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
        assertTrue(types.contains(DCodeEventType.AGENT_RUN_STARTED.name()), types.toString());
        assertTrue(types.contains(DCodeEventType.AGENT_RUN_COMPLETED.name()), types.toString());
        assertTrue(types.contains(DCodeEventType.DECISION_RECORDED.name()), types.toString());
        assertTrue(types.contains(DCodeEventType.EVALUATION_COMPLETED.name()), types.toString());
        assertTrue(types.contains(DCodeEventType.HANDOFF_RECORDED.name()), types.toString());
        assertTrue(types.contains(DCodeEventType.PROCESS_UPDATED.name()), types.toString());
        eventLog.close();
    }
}
