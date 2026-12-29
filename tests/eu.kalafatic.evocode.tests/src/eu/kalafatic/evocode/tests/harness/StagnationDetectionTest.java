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
 * Stagnation detection (Scenario L): when rework repeatedly reports the same findings,
 * the harness records a STAGNATION_DETECTED decision and fails the strategy instead of
 * exhausting the rework budget retrying an approach that is not progressing.
 */
class StagnationDetectionTest {

    @TempDir
    Path temp;

    @Test
    void repeatedIdenticalFindingsTriggerStagnation() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("s.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        Workspace workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                root.toString());
        workspace = workspaces.addRepository(workspace.id(), new RepositoryRef("p1",
                "project", repoDir.toString(), null, "master",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);

        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new WriteFileTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/X.java\","
                        + "\"content\":\"public class X {}\"}}",
                "{\"final\":\"wrote X.java\"}",
                "{\"verdict\":\"NEEDS_REWORK\",\"findings\":\"missing greet()\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"add greet()\"}",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/X.java\","
                        + "\"content\":\"public class X {}\"}}",
                "{\"final\":\"still no greet()\"}",
                "{\"verdict\":\"NEEDS_REWORK\",\"findings\":\"missing greet()\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"add greet()\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessions);
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine, loop,
                new ChangeManager(ops), bus);
        executor.setEvaluationEngine(new EvaluationEngine(providers, router));
        SqliteProcessService processes = new SqliteProcessService(db);
        executor.setProcessSupplier(() -> processes);
        executor.setMaxReworkCycles(3);
        executor.setStagnationThreshold(2);

        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "s", workspace.id(), null, null, null, null));
        executor.submit(session.getId(), "Add greet() to X.");

        SessionState state;
        for (int i = 0; i < 200; i++) {
            state = sessions.getSession(session.getId()).orElseThrow().getState();
            if (state.isTerminal()) {
                break;
            }
            Thread.sleep(50);
        }

        assertEquals(SessionState.FAILED, sessions.getSession(session.getId()).orElseThrow()
                .getState());

        var process = processes.getProcess(session.getId()).orElseThrow();
        var strategies = processes.strategiesOf(process.id());
        assertTrue(strategies.stream().anyMatch(s -> s.status().equals(Strategy.FAILED)
                && s.outcome() != null && s.outcome().startsWith("stagnation:")),
                strategies.toString());
        assertTrue(processes.decisionsOf(process.id()).stream()
                .anyMatch(d -> d.kind().equals("STAGNATION_DETECTED")));
    }
}
