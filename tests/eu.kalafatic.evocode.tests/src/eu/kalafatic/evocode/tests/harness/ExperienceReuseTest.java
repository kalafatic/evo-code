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
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteExperienceService;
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
 * Persistent experience reuse (Scenario K): a validated success pattern from one task is
 * retrieved before strategy selection in a related task, so past outcomes influence future
 * execution. Verified facts are distinguished from unverified model-generated content.
 */
class ExperienceReuseTest {

    @TempDir
    Path temp;

    private record Harness(SessionExecutor executor, SqliteSessionService sessions,
                           String workspaceId, SqliteProcessService processes,
                           SqliteExperienceService experience) {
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("e.db"));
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
        // One scripted provider covering BOTH tasks in sequence.
        providers.register(new FakeLlmProvider(
                // Task A: success (records a verified success pattern).
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { }\"}}",
                "{\"final\":\"Created Greeter class.\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"Greeter class present\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}",
                // Task B: related task (retrieves the success pattern).
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"Added greet() to Greeter.\"}",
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
        SqliteExperienceService experience = new SqliteExperienceService(db);
        executor.setProcessSupplier(() -> processes);
        executor.setExperienceSupplier(() -> experience);
        return new Harness(executor, sessions, workspace.id(), processes, experience);
    }

    @Test
    void relatedTaskRetrievesValidatedPreviousExperience() throws Exception {
        Harness h = build();

        var first = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "taskA", h.workspaceId(), null, null, null, null));
        h.executor().submit(first.getId(), "Add a Greeter class to the project.");
        assertEquals(SessionState.WAITING_FOR_APPROVAL, await(h.sessions(), first.getId()));

        var successes = h.experience().list(eu.kalafatic.evocode.core.model.Experience
                .SUCCESS_PATTERN);
        assertTrue(successes.size() >= 1, "task A must record a verified success pattern");
        assertTrue(successes.get(0).verified());

        var second = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "taskB", h.workspaceId(), null, null, null, null));
        h.executor().submit(second.getId(), "Add a greet() method to the Greeter class.");
        assertEquals(SessionState.WAITING_FOR_APPROVAL, await(h.sessions(), second.getId()));

        var processB = h.processes().getProcess(second.getId()).orElseThrow();
        assertTrue(h.processes().decisionsOf(processB.id()).stream()
                        .anyMatch(d -> d.kind().equals("EXPERIENCE_RETRIEVED")),
                h.processes().decisionsOf(processB.id()).toString());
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
