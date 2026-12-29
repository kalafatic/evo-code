package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime;
import eu.kalafatic.evocode.harness.agent.SubagentResultIntegrator;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Controlled integration and verification of independently produced sub-agent changes:
 * the integrator attributes each produced file to its owning sub-agent run and detects
 * conflicting ownership of the same file, without creating a parallel execution/session
 * architecture.
 */
class SubagentIntegrationTest {

    @TempDir
    Path temp;

    private record Setup(DefaultProviderRegistry providers, DefaultModelRouter router,
                         ToolCallingAgentLoop loop, AgentEngine agentEngine,
                         InMemoryEventBus bus, SqliteSessionService sessions,
                         Workspace workspace, RepositoryOperations ops, ToolEngine toolEngine) {
    }

    private Setup setUp() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("i.db"));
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

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessions);
        return new Setup(providers, router, loop, agentEngine, bus, sessions, workspace, ops,
                toolEngine);
    }

    private MultiAgentRuntime.Context context(String sessionId, Setup s) {
        return new MultiAgentRuntime.Context() {
            @Override
            public eu.kalafatic.evocode.core.model.Session session() {
                return s.sessions().getSession(sessionId).orElseThrow();
            }

            @Override
            public Workspace workspace() {
                return s.workspace();
            }

            @Override
            public RepositoryOperations repositories() {
                return s.ops();
            }

            @Override
            public eu.kalafatic.evocode.config.git.GitAccountManager gitAccounts() {
                return null;
            }

            @Override
            public java.util.function.BooleanSupplier cancellationRequested() {
                return () -> false;
            }

            @Override
            public String parentRunId() {
                return "parent-run";
            }
        };
    }

    @Test
    void independentChangesAreAttributedAndIntegrated() throws Exception {
        Setup s = setUp();
        s.providers().register(FakeLlmProvider.withId("sub-a",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/A.java\","
                        + "\"content\":\"public class A {}\"}}",
                "{\"final\":\"wrote A.java\"}"));
        s.providers().register(FakeLlmProvider.withId("sub-b",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/B.java\","
                        + "\"content\":\"public class B {}\"}}",
                "{\"final\":\"wrote B.java\"}"));

        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "integrate", s.workspace().id(), null, null, null, null));
        s.sessions().transition(session.getId(), SessionState.RUNNING);

        MultiAgentRuntime runtime = new MultiAgentRuntime(s.providers(), s.router(), s.loop(),
                s.agentEngine(), s.bus(), () -> s.sessions(), () -> null,
                () -> s.toolEngine());
        var results = runtime.run(List.of(
                new MultiAgentRuntime.SubTask("a", "write A", AgentRole.ANALYZER, "sub-a",
                        "fake-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("b", "write B", AgentRole.BUILD, "sub-b",
                        "fake-model", List.of(), List.of())),
                context(session.getId(), s));

        SubagentResultIntegrator integrator = new SubagentResultIntegrator(
                () -> s.toolEngine(), s.bus());
        var report = integrator.integrate(session.getId(), results);

        assertTrue(report.clean(), report.toString());
        assertEquals(2, report.changeCount(), report.toString());
        assertTrue(report.producedFiles().containsKey("project/src/A.java"), report.toString());
        assertTrue(report.producedFiles().containsKey("project/src/B.java"), report.toString());
        assertEquals(AgentRole.ANALYZER,
                report.producedFiles().get("project/src/A.java").get(0).role());
        assertEquals(AgentRole.BUILD,
                report.producedFiles().get("project/src/B.java").get(0).role());
    }

    @Test
    void conflictingFileOwnershipIsDetectedFromActualChanges() throws Exception {
        Setup s = setUp();
        s.providers().register(FakeLlmProvider.withId("sub-a",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Shared.java\","
                        + "\"content\":\"public class Shared { int a; }\"}}",
                "{\"final\":\"wrote Shared.java\"}"));
        s.providers().register(FakeLlmProvider.withId("sub-b",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Shared.java\","
                        + "\"content\":\"public class Shared { int b; }\"}}",
                "{\"final\":\"also wrote Shared.java\"}"));

        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "conflict", s.workspace().id(), null, null, null, null));
        s.sessions().transition(session.getId(), SessionState.RUNNING);

        MultiAgentRuntime runtime = new MultiAgentRuntime(s.providers(), s.router(), s.loop(),
                s.agentEngine(), s.bus(), () -> s.sessions(), () -> null,
                () -> s.toolEngine());
        var results = runtime.run(List.of(
                new MultiAgentRuntime.SubTask("a", "write Shared", AgentRole.ANALYZER,
                        "sub-a", "fake-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("b", "write Shared too", AgentRole.BUILD,
                        "sub-b", "fake-model", List.of(), List.of())),
                context(session.getId(), s));

        SubagentResultIntegrator integrator = new SubagentResultIntegrator(
                () -> s.toolEngine(), s.bus());
        var report = integrator.integrate(session.getId(), results);

        assertFalse(report.clean(), "two sub-agents writing the same file must conflict");
        assertTrue(report.conflicts().contains("project/src/Shared.java"), report.toString());
    }

    @Test
    void runtimeDetectsConflictingWritesDuringExecution() throws Exception {
        Setup s = setUp();
        s.providers().register(FakeLlmProvider.withId("sub-a",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Shared.java\","
                        + "\"content\":\"public class Shared { int a; }\"}}",
                "{\"final\":\"wrote Shared.java\"}"));
        s.providers().register(FakeLlmProvider.withId("sub-b",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Shared.java\","
                        + "\"content\":\"public class Shared { int b; }\"}}",
                "{\"final\":\"also wrote Shared.java\"}"));

        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "live-conflict", s.workspace().id(), null, null, null, null));
        s.sessions().transition(session.getId(), SessionState.RUNNING);

        MultiAgentRuntime runtime = new MultiAgentRuntime(s.providers(), s.router(), s.loop(),
                s.agentEngine(), s.bus(), () -> s.sessions(), () -> null,
                () -> s.toolEngine());
        var results = runtime.run(List.of(
                new MultiAgentRuntime.SubTask("a", "write Shared", AgentRole.ANALYZER,
                        "sub-a", "fake-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("b", "write Shared too", AgentRole.BUILD,
                        "sub-b", "fake-model", List.of(), List.of())),
                context(session.getId(), s));

        // The runtime detects the ownership conflict DURING execution: exactly one of the
        // two sub-agents is failed with a resource-conflict error before the batch completes.
        long failed = results.stream().filter(r -> !r.success()).count();
        assertEquals(1, failed, results.toString());
        assertTrue(results.stream().anyMatch(r -> r.error() != null
                && r.error().contains("Resource conflict")), results.toString());
    }
}
