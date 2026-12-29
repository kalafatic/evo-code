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
import eu.kalafatic.evocode.harness.strategy.StrategyPlanner;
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
 * Genuine strategy evolution (Scenarios C/D/L): a failed strategy produces materially
 * different alternatives that are recorded and rejected/selected, and stagnation triggers
 * a strategy switch (changing the approach) rather than mere termination.
 */
class StrategyEvolutionTest {

    @TempDir
    Path temp;

    private record Harness(SessionExecutor executor, SqliteSessionService sessions,
                           String workspaceId, SqliteProcessService processes, Path repoDir) {
    }

    private Harness build(FakeLlmProvider provider, int maxRework, int stagnation)
            throws Exception {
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
        executor.setProcessSupplier(() -> processes);
        executor.setStrategyPlanner(new StrategyPlanner(() -> processes, bus));
        executor.setMaxReworkCycles(maxRework);
        executor.setStagnationThreshold(stagnation);
        return new Harness(executor, sessions, workspace.id(), processes, repoDir);
    }

    @Test
    void failedStrategyProducesMateriallyDifferentAlternative() throws Exception {
        Harness h = build(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { }\"}}",
                "{\"final\":\"Created Greeter class.\"}",
                "{\"verdict\":\"NEEDS_REWORK\",\"findings\":\"missing greet() method\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"add a greet() method\"}",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"Added greet() method.\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"greet() present\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}"), 2, 2);

        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "evo", h.workspaceId(), null, null, null, null));
        h.executor().submit(session.getId(), "Add a greet() method to Greeter.");

        assertEquals(SessionState.WAITING_FOR_APPROVAL, await(h.sessions(), session.getId()));

        String content = Files.readString(h.repoDir().resolve("src/Greeter.java"));
        assertTrue(content.contains("greet()"), content);

        var process = h.processes().getProcess(session.getId()).orElseThrow();
        var strategies = h.processes().strategiesOf(process.id());
        // Initial + selected + rejected alternatives (all retained).
        var completed = strategies.stream()
                .filter(s -> s.status().equals(Strategy.COMPLETED)).toList();
        assertEquals(1, completed.size(), strategies.toString());
        assertTrue(!completed.get(0).name().equals("Initial strategy"),
                "selected strategy must be materially different from the initial approach");
        assertTrue(strategies.stream().anyMatch(s -> s.status().equals(Strategy.REJECTED)),
                "rejected alternatives must be recorded");
        assertTrue(strategies.stream().anyMatch(s -> s.status().equals(Strategy.FAILED)));

        var decisions = h.processes().decisionsOf(process.id());
        assertTrue(decisions.stream().anyMatch(d -> d.kind().equals("STRATEGY_SELECTED")),
                decisions.toString());
        assertTrue(decisions.stream().anyMatch(d -> d.kind().equals("EVALUATION_ACCEPTED")));
    }

    @Test
    void stagnationLeadsToStrategyAdaptation() throws Exception {
        Harness h = build(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/X.java\","
                        + "\"content\":\"public class X { }\"}}",
                "{\"final\":\"wrote X\"}",
                "{\"verdict\":\"NEEDS_REWORK\",\"findings\":\"missing greet()\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"add greet()\"}",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/X.java\","
                        + "\"content\":\"public class X { }\"}}",
                "{\"final\":\"still no greet()\"}",
                "{\"verdict\":\"NEEDS_REWORK\",\"findings\":\"missing greet()\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"add greet()\"}",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/X.java\","
                        + "\"content\":\"public class X { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"added greet() via a new approach\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"greet() present\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}"), 3, 2);

        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "stag", h.workspaceId(), null, null, null, null));
        h.executor().submit(session.getId(), "Add greet() to X.");

        assertEquals(SessionState.WAITING_FOR_APPROVAL, await(h.sessions(), session.getId()));
        assertTrue(Files.readString(h.repoDir().resolve("src/X.java")).contains("greet()"));

        var process = h.processes().getProcess(session.getId()).orElseThrow();
        var decisions = h.processes().decisionsOf(process.id());
        assertTrue(decisions.stream().anyMatch(d -> d.kind().equals("STAGNATION_DETECTED")),
                decisions.toString());
        assertTrue(decisions.stream().anyMatch(d -> d.kind().equals("STRATEGY_SWITCHED")),
                decisions.toString());
        assertTrue(decisions.stream().anyMatch(d -> d.kind().equals("EVALUATION_ACCEPTED")));

        var strategies = h.processes().strategiesOf(process.id());
        assertTrue(strategies.stream().anyMatch(s -> s.status().equals(Strategy.COMPLETED)
                        && !s.name().equals("Initial strategy")),
                strategies.toString());
    }

    private static SessionState await(SqliteSessionService sessions, String id)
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
