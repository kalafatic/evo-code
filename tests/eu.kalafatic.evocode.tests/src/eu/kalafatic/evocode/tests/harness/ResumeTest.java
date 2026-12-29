package eu.kalafatic.evocode.tests.harness;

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
import eu.kalafatic.evocode.persistence.service.SqliteHandoffService;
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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Durable resume (Scenario E/H): an interrupted task resumes from its latest durable handoff
 * in the same session — the process state is reconstructed, completed work is reconciled,
 * and the responsible agent continues without a new session.
 */
class ResumeTest {

    @TempDir
    Path temp;

    @Test
    void interruptedTaskResumesFromDurableHandoff() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("r.db"));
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
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"Added greet() method.\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"greet() present\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, contextEngine, sessions);
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine, loop,
                new ChangeManager(ops), bus);
        executor.setEvaluationEngine(new EvaluationEngine(providers, router));

        SqliteProcessService processes = new SqliteProcessService(db);
        SqliteHandoffService handoffs = new SqliteHandoffService(db);
        executor.setProcessSupplier(() -> processes);
        executor.setHandoffSupplier(() -> handoffs);

        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "resume", workspace.id(), null, null, null, null));
        String sessionId = session.getId();
        sessions.transition(sessionId, SessionState.RUNNING);
        sessions.transition(sessionId, SessionState.SUSPENDED);

        // A durable checkpoint: the first agent run already produced work before a crash.
        handoffs.record(new Handoff(UUID.randomUUID().toString(), sessionId, null, null,
                "Add a greet() method to Greeter.", null,
                "Created Greeter class.", "Add greet() method and verify.",
                null, "src/Greeter.java", null, null, "add greet()", Instant.now()));

        executor.resume(sessionId);

        for (int i = 0; i < 200; i++) {
            SessionState state = sessions.getSession(sessionId).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                break;
            }
            Thread.sleep(50);
        }

        assertEquals(SessionState.WAITING_FOR_APPROVAL, sessions.getSession(sessionId)
                .orElseThrow().getState());
        assertTrue(Files.readString(repoDir.resolve("src/Greeter.java")).contains("greet()"));

        // The resumed run recorded a "Resume from handoff" strategy (a continuation, not a
        // fresh initial strategy) and documented the completed work.
        var process = processes.getProcess(sessionId).orElseThrow();
        assertTrue(processes.strategiesOf(process.id()).stream()
                        .anyMatch(s -> s.name().equals("Resume from handoff")
                                && s.status().equals(Strategy.COMPLETED)),
                processes.strategiesOf(process.id()).toString());
        assertTrue(sessions.listMessages(sessionId).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Resuming from durable handoff")
                                && m.content().contains("Created Greeter class.")),
                "resume must document completed work to prevent duplicate execution");
    }
}
