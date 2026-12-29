package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.Delegation;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteDelegationService;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase-3 delegation regressions: child failures/timeouts propagate as structured
 * results, delegations persist real terminal state (never QUEUED), duplicate delegation
 * is prevented, parent waits for real child completion, and read-only roles cannot
 * mutate the workspace.
 */
class DelegationRuntimeRegressionTest {

    @TempDir
    Path temp;

    private record Setup(DefaultProviderRegistry providers, DefaultModelRouter router,
                         ToolCallingAgentLoop loop, AgentEngine agentEngine,
                         InMemoryEventBus bus, SqliteSessionService sessions,
                         SqliteDelegationService delegations, ToolEngine toolEngine,
                         Workspace workspace, RepositoryOperations ops) {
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("d.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        SqliteDelegationService delegations = new SqliteDelegationService(db);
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
        return new Setup(providers, router, loop, agentEngine, bus, sessions, delegations,
                toolEngine, workspace, ops);
    }

    private MultiAgentRuntime runtime(Setup s) {
        return new MultiAgentRuntime(s.providers(), s.router(), s.loop(), s.agentEngine(),
                s.bus(), () -> s.sessions(), () -> s.delegations(),
                () -> s.toolEngine());
    }

    private MultiAgentRuntime.Context context(Setup s, String sessionId) {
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

    private String newRunningSession(Setup s) {
        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "delegation", s.workspace().id(), null, null, null, null));
        s.sessions().transition(session.getId(), SessionState.RUNNING);
        return session.getId();
    }

    /** Provider that ignores interruption for a bounded interval, simulating a slow child. */
    static final class SlowProvider implements LlmProvider {
        private final String id;
        private final long sleepMs;
        private final AtomicInteger calls = new AtomicInteger();

        SlowProvider(String id, long sleepMs) {
            this.id = id;
            this.sleepMs = sleepMs;
        }

        @Override
        public String providerId() {
            return id;
        }

        @Override
        public String displayName() {
            return id;
        }

        @Override
        public String baseUrl() {
            return "fake://" + id;
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("slow-model", "slow", id, 4096, true));
        }

        @Override
        public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            calls.incrementAndGet();
            long deadline = System.currentTimeMillis() + sleepMs;
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(Math.min(100, deadline - System.currentTimeMillis()));
                } catch (InterruptedException e) {
                    Thread.interrupted();
                }
            }
            return new ChatResponse("{\"final\":\"slow done\"}", "stop", 1, 1);
        }
    }

    @Test
    void childFailurePropagatesAsStructuredResultAndPersistedFailure() throws Exception {
        Setup s = setUp();
        s.providers().register(FakeLlmProvider.throwing());
        String sessionId = newRunningSession(s);
        var results = runtime(s).run(List.of(
                new MultiAgentRuntime.SubTask("f1", "fails", AgentRole.ANALYZER,
                        "fake-throwing", "fake-model", List.of(), List.of())),
                context(s, sessionId));

        assertEquals(1, results.size());
        var result = results.get(0);
        assertFalse(result.success());
        assertEquals(Delegation.FAILED, result.state());
        assertNotNull(result.error());
        assertTrue(result.error().contains("simulated provider failure"), result.error());
        var stored = s.delegations().get("f1").orElseThrow();
        assertEquals(Delegation.FAILED, stored.state());
        assertNotNull(stored.agentRunId(), "owning agent run id must be persisted");
        assertFalse(Delegation.QUEUED.equals(stored.state()));
        assertNotNull(stored.completedAt());
    }

    @Test
    void childTimeoutIsEnforcedAndPropagatedAsStructuredFailure() throws Exception {
        Setup s = setUp();
        s.providers().register(new SlowProvider("slow", 4000));
        String sessionId = newRunningSession(s);
        MultiAgentRuntime runtime = runtime(s);
        runtime.setChildTimeoutSeconds(1);
        long start = System.currentTimeMillis();
        var results = runtime.run(List.of(
                new MultiAgentRuntime.SubTask("slow-1", "slow child", AgentRole.ANALYZER,
                        "slow", "slow-model", List.of(), List.of())),
                context(s, sessionId));
        long elapsed = System.currentTimeMillis() - start;

        assertEquals(1, results.size());
        var result = results.get(0);
        assertFalse(result.success());
        assertEquals(Delegation.FAILED, result.state());
        assertTrue(result.error().contains("timed out"), result.error());
        assertTrue(elapsed < 3500, "timeout must not wait for the slow child: " + elapsed);
        var stored = s.delegations().get("slow-1").orElseThrow();
        assertEquals(Delegation.FAILED, stored.state());
        assertTrue(stored.error().contains("timed out"), stored.error());
    }

    @Test
    void duplicateDelegationIsPreventedAndCompletedResultReused() throws Exception {
        Setup s = setUp();
        FakeLlmProvider provider = FakeLlmProvider.withId("once",
                "{\"final\":\"done once\"}");
        s.providers().register(provider);
        String sessionId = newRunningSession(s);
        MultiAgentRuntime runtime = runtime(s);
        MultiAgentRuntime.Context ctx = context(s, sessionId);
        var tasks = List.of(new MultiAgentRuntime.SubTask("dup-1", "analyze project",
                AgentRole.ANALYZER, "once", "fake-model", List.of(), List.of()));

        var first = runtime.run(tasks, ctx);
        assertTrue(first.get(0).success(), first.toString());
        assertEquals(1, provider.requests().size());
        assertEquals(1, s.delegations().listBySession(sessionId).size());
        assertEquals(Delegation.COMPLETED,
                s.delegations().get("dup-1").orElseThrow().state());

        var second = runtime.run(tasks, ctx);
        assertTrue(second.get(0).success(), second.toString());
        assertEquals("done once", second.get(0).summary());
        assertEquals(1, provider.requests().size(),
                "completed duplicate delegation must not execute again");
        assertEquals(1, s.delegations().listBySession(sessionId).size(),
                "duplicate delegation must not create a second record");
    }

    @Test
    void parentWaitsForRealChildCompletionAndIntegratesResult() throws Exception {
        Setup s = setUp();
        s.providers().register(FakeLlmProvider.withId("writer",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Child.java\","
                        + "\"content\":\"public class Child {}\"}}",
                "{\"final\":\"wrote Child.java\"}"));
        String sessionId = newRunningSession(s);
        var results = runtime(s).run(List.of(
                new MultiAgentRuntime.SubTask("child-write", "write Child.java",
                        AgentRole.ANALYZER, "writer", "fake-model", List.of(), List.of())),
                context(s, sessionId));

        assertEquals(1, results.size());
        assertTrue(results.get(0).success(), results.toString());
        assertEquals("wrote Child.java", results.get(0).summary());
        assertTrue(Files.exists(s.workspace().rootPath() == null ? temp
                        : Path.of(s.workspace().rootPath()).resolve("project/src/Child.java")),
                "parent must not receive a result before the child has actually completed");
    }

    @Test
    void readOnlyRolesCannotMutateWorkspace() throws Exception {
        Setup s = setUp();
        for (AgentRole role : List.of(AgentRole.TESTER, AgentRole.REVIEWER)) {
            String providerId = "ro-" + role.name().toLowerCase();
            String fileName = "project/src/Forbidden-" + role.name() + ".java";
            s.providers().register(FakeLlmProvider.withId(providerId,
                    "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"" + fileName
                            + "\",\"content\":\"public class Forbidden {}\"}}",
                    "{\"final\":\"could not write\"}"));
            String sessionId = newRunningSession(s);
            var results = runtime(s).run(List.of(
                    new MultiAgentRuntime.SubTask("ro-" + role.name(), "write file",
                            role, providerId, "fake-model", List.of(), List.of())),
                    context(s, sessionId));
            var result = results.get(0);
            assertFalse(result.success(), role + " must not succeed with a blocked mutation");
            assertEquals(Delegation.FAILED, result.state());
            Path file = Path.of(s.workspace().rootPath()).resolve(fileName);
            assertFalse(Files.exists(file), role + " must not create workspace files");
            boolean blockedRecorded = s.toolEngine().callsOf(sessionId).stream()
                    .anyMatch(call -> call.toolName().equals("write_file")
                            && call.errorMessage() != null
                            && call.errorMessage().contains("read-only"));
            assertTrue(blockedRecorded,
                    role + " write_file must be rejected by the read-only policy");
        }
    }
}
