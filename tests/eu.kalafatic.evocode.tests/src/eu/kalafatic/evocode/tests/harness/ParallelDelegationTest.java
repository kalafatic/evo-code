package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.EvoCodeEvent;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.ListFilesTool;
import eu.kalafatic.evocode.harness.tools.ReadFileTool;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Genuine dynamic multi-agent runtime (Scenarios B/F): independent subagents actually
 * execute concurrently within one parent session, delegations are durably recorded with
 * parent/child relationships, and conflicting file ownership is detected rather than
 * allowed to race.
 */
class ParallelDelegationTest {

    @TempDir
    Path temp;

    /** A provider whose completions overlap: proves genuine concurrent execution. */
    static final class ConcurrentProvider implements LlmProvider {
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();

        @Override
        public String providerId() {
            return "sub";
        }

        @Override
        public String displayName() {
            return "Concurrent Test Provider";
        }

        @Override
        public String baseUrl() {
            return "fake://concurrent";
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("sub-model", "Sub", "sub", 4096, true));
        }

        @Override
        public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            return new ChatResponse("{\"final\":\"sub done\"}", "stop", 1, 1);
        }
    }

    private record Setup(SqliteDatabaseManager db, SqliteSessionService sessions,
                         Workspace workspace, RepositoryOperations ops,
                         InMemoryEventBus bus, AgentEngine agentEngine,
                         ToolCallingAgentLoop loop, DefaultProviderRegistry providers,
                         DefaultModelRouter router) {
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("multi.db"));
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
        registry.register(new ListFilesTool());
        registry.register(new ReadFileTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"delegate_task\",\"arguments\":{\"tasks\":["
                        + "{\"task\":\"list files\",\"role\":\"ANALYZER\","
                        + "\"providerId\":\"sub\",\"modelId\":\"sub-model\"},"
                        + "{\"task\":\"read README\",\"role\":\"ANALYZER\","
                        + "\"providerId\":\"sub\",\"modelId\":\"sub-model\"}]}}",
                "{\"final\":\"Delegated and integrated both subtasks.\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessions);
        return new Setup(db, sessions, workspace, ops, bus, agentEngine, loop, providers,
                router);
    }

    @Test
    void twoIndependentSubagentsExecuteConcurrently() throws Exception {
        Setup setup = setUp();
        ConcurrentProvider sub = new ConcurrentProvider();
        setup.providers().register(sub);

        MultiAgentRuntime runtime = new MultiAgentRuntime(setup.providers(), setup.router(),
                setup.loop(), setup.agentEngine(), setup.bus(), () -> setup.sessions(),
                () -> new SqliteDelegationService(setup.db()));
        runtime.setMaxConcurrent(4);

        var session = setup.sessions().createSession(new SessionService.CreateSessionRequest(
                "parallel", setup.workspace().id(), null, null, null, null));
        var parent = setup.agentEngine().startRun(session.getId(), AgentRole.MAIN, "fake",
                "fake-model");

        var context = contextOf(session, setup, parent.id());
        var results = runtime.run(List.of(
                new MultiAgentRuntime.SubTask("a", "list files", AgentRole.ANALYZER,
                        "sub", "sub-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("b", "read README", AgentRole.ANALYZER,
                        "sub", "sub-model", List.of(), List.of())), context);

        assertEquals(2, results.size(), results.toString());
        assertTrue(results.stream().allMatch(MultiAgentRuntime.DelegationResult::success),
                results.toString());

        // Genuine concurrency: both sub-agents overlapped in their provider's complete().
        assertEquals(2, sub.maxInFlight.get(), "subagents must run concurrently");

        // Parent/child execution relationships: parent MAIN + two ANALYZER children.
        var runs = setup.agentEngine().runsOf(session.getId());
        assertEquals(3, runs.size(), runs.toString());
        assertEquals(AgentRole.MAIN, runs.get(0).role());

        // Durable delegations with the correct parent agent run.
        var delegations = new SqliteDelegationService(setup.db()).listByParent(parent.id());
        assertEquals(2, delegations.size(), delegations.toString());
        assertTrue(delegations.stream().allMatch(d -> d.parentAgentRunId().equals(parent.id())));

        setup.agentEngine().finishRun(parent.id(),
                eu.kalafatic.evocode.core.model.ExecutionState.COMPLETED, "done");
    }

    @Test
    void conflictingFileOwnershipIsDetected() throws Exception {
        Setup setup = setUp();
        ConcurrentProvider sub = new ConcurrentProvider();
        setup.providers().register(sub);

        List<EvoCodeEvent> conflicts = new CopyOnWriteArrayList<>();
        setup.bus().subscribe(e -> e.type() == EvoCodeEventType.DELEGATION_CONFLICT,
                conflicts::add);

        MultiAgentRuntime runtime = new MultiAgentRuntime(setup.providers(), setup.router(),
                setup.loop(), setup.agentEngine(), setup.bus(), () -> setup.sessions(),
                () -> new SqliteDelegationService(setup.db()));

        var session = setup.sessions().createSession(new SessionService.CreateSessionRequest(
                "conflict", setup.workspace().id(), null, null, null, null));
        var parent = setup.agentEngine().startRun(session.getId(), AgentRole.MAIN, "fake",
                "fake-model");

        var results = runtime.run(List.of(
                new MultiAgentRuntime.SubTask("a", "write X", AgentRole.ANALYZER, "sub",
                        "sub-model", List.of(), List.of("project/src/X.java")),
                new MultiAgentRuntime.SubTask("b", "write X too", AgentRole.ANALYZER, "sub",
                        "sub-model", List.of(), List.of("project/src/X.java"))),
                contextOf(session, setup, parent.id()));

        // Exactly one conflict: one owner runs, the other is failed before racing.
        assertEquals(2, results.size());
        long failed = results.stream().filter(r -> !r.success()).count();
        assertEquals(1, failed, results.toString());
        assertEquals(1, conflicts.size(), "DELEGATION_CONFLICT event must be published");
        assertTrue(results.stream().anyMatch(r -> r.error() != null
                && r.error().contains("Resource conflict")), results.toString());
    }

    private static MultiAgentRuntime.Context contextOf(
            eu.kalafatic.evocode.core.model.Session session, Setup setup, String parentRunId) {
        return new MultiAgentRuntime.Context() {
            @Override
            public eu.kalafatic.evocode.core.model.Session session() {
                return session;
            }

            @Override
            public Workspace workspace() {
                return setup.workspace();
            }

            @Override
            public RepositoryOperations repositories() {
                return setup.ops();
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
                return parentRunId;
            }
        };
    }
}
