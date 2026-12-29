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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Orchestration verification for the multi-agent runtime: dependency scheduling (ordering
 * and blocked-on-failure), the concurrent-resource limit, and cancellation propagation.
 */
class MultiAgentRuntimeTest {

    @TempDir
    Path temp;

    /** A provider that runs a hook before returning a fixed final answer. */
    static final class ObservingProvider implements LlmProvider {
        private final String id;
        private final Runnable onComplete;
        private final AtomicInteger calls = new AtomicInteger();

        ObservingProvider(String id, Runnable onComplete) {
            this.id = id;
            this.onComplete = onComplete;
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
            return List.of(new ModelDefinition(id + "-model", id, id, 4096, true));
        }

        @Override
        public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            calls.incrementAndGet();
            onComplete.run();
            return new ChatResponse("{\"final\":\"done\"}", "stop", 1, 1);
        }
    }

    /** A provider that blocks, tracking in-flight concurrency. */
    static final class BlockingProvider implements LlmProvider {
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        private final long sleepMs;

        BlockingProvider(long sleepMs) {
            this.sleepMs = sleepMs;
        }

        @Override
        public String providerId() {
            return "block";
        }

        @Override
        public String displayName() {
            return "block";
        }

        @Override
        public String baseUrl() {
            return "fake://block";
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("block-model", "b", "block", 4096, true));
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
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            return new ChatResponse("{\"final\":\"done\"}", "stop", 1, 1);
        }
    }

    private record Setup(DefaultProviderRegistry providers, DefaultModelRouter router,
                         ToolCallingAgentLoop loop, AgentEngine agentEngine,
                         InMemoryEventBus bus, SqliteSessionService sessions,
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("m.db"));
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
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessions);
        return new Setup(providers, router, loop, agentEngine, bus, sessions, workspace, ops);
    }

    private MultiAgentRuntime runtime(Setup s) {
        return new MultiAgentRuntime(s.providers(), s.router(), s.loop(), s.agentEngine(),
                s.bus(), () -> s.sessions(), () -> null);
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
    void dependencySchedulingOrdersSubtasks() throws Exception {
        Setup s = setUp();
        AtomicBoolean depDone = new AtomicBoolean(false);
        AtomicBoolean dependentSawDepDone = new AtomicBoolean(false);
        ObservingProvider a = new ObservingProvider("dep-a", () -> depDone.set(true));
        ObservingProvider b = new ObservingProvider("dep-b",
                () -> dependentSawDepDone.set(depDone.get()));
        s.providers().register(a);
        s.providers().register(b);

        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "dep", s.workspace().id(), null, null, null, null));
        var results = runtime(s).run(List.of(
                new MultiAgentRuntime.SubTask("a", "produce", AgentRole.ANALYZER, "dep-a",
                        "dep-a-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("b", "consume", AgentRole.TESTER, "dep-b",
                        "dep-b-model", List.of("a"), List.of())),
                context(session.getId(), s));

        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(MultiAgentRuntime.DelegationResult::success),
                results.toString());
        // The dependent subtask must have observed its dependency complete first.
        assertTrue(dependentSawDepDone.get(), "dependent ran before its dependency finished");
    }

    @Test
    void failedDependencyBlocksDependent() throws Exception {
        Setup s = setUp();
        AtomicBoolean dependentRan = new AtomicBoolean(false);
        s.providers().register(FakeLlmProvider.throwing());
        s.providers().register(new ObservingProvider("dep-b", () -> dependentRan.set(true)));

        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "blocked", s.workspace().id(), null, null, null, null));
        var results = runtime(s).run(List.of(
                new MultiAgentRuntime.SubTask("a", "fails", AgentRole.ANALYZER,
                        "fake-throwing", "fake-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("b", "never runs", AgentRole.TESTER, "dep-b",
                        "dep-b-model", List.of("a"), List.of())),
                context(session.getId(), s));

        MultiAgentRuntime.DelegationResult b = results.stream()
                .filter(r -> r.id().equals("b")).findFirst().orElseThrow();
        assertEquals("BLOCKED", b.state(), results.toString());
        assertFalse(b.success());
        assertFalse(dependentRan.get(), "dependent must not run when its dependency fails");
    }

    @Test
    void resourceLimitCapsConcurrentSubagents() throws Exception {
        Setup s = setUp();
        BlockingProvider provider = new BlockingProvider(150);
        s.providers().register(provider);

        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "limit", s.workspace().id(), null, null, null, null));
        MultiAgentRuntime runtime = runtime(s);
        runtime.setMaxConcurrent(2);
        var results = runtime.run(List.of(
                new MultiAgentRuntime.SubTask("a", "1", AgentRole.ANALYZER, "block",
                        "block-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("b", "2", AgentRole.ANALYZER, "block",
                        "block-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("c", "3", AgentRole.ANALYZER, "block",
                        "block-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("d", "4", AgentRole.ANALYZER, "block",
                        "block-model", List.of(), List.of())),
                context(session.getId(), s));

        assertEquals(4, results.size());
        assertTrue(results.stream().allMatch(MultiAgentRuntime.DelegationResult::success));
        // The concurrency bound (2) must be enforced: never 4 at once.
        assertEquals(2, provider.maxInFlight.get(),
                "resource limit must cap concurrent sub-agents at maxConcurrent");
    }

    @Test
    void cancellationPropagatesToSubagents() throws Exception {
        Setup s = setUp();
        BlockingProvider provider = new BlockingProvider(400);
        s.providers().register(provider);

        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "cancel", s.workspace().id(), null, null, null, null));
        AtomicBoolean cancelled = new AtomicBoolean(false);
        MultiAgentRuntime.Context context = new MultiAgentRuntime.Context() {
            @Override
            public eu.kalafatic.evocode.core.model.Session session() {
                return s.sessions().getSession(session.getId()).orElseThrow();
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
                return cancelled::get;
            }

            @Override
            public String parentRunId() {
                return "parent-run";
            }
        };
        MultiAgentRuntime runtime = runtime(s);
        java.util.concurrent.atomic.AtomicReference<List<MultiAgentRuntime.DelegationResult>> ref =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker = new Thread(() -> ref.set(runtime.run(List.of(
                new MultiAgentRuntime.SubTask("a", "1", AgentRole.ANALYZER, "block",
                        "block-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("b", "2", AgentRole.ANALYZER, "block",
                        "block-model", List.of(), List.of())), context)));
        worker.start();
        Thread.sleep(150); // let both sub-agents enter their completion
        cancelled.set(true);
        worker.join(10_000);

        var results = ref.get();
        assertTrue(results != null && results.size() == 2, "expected two results");
        assertTrue(results.stream().noneMatch(MultiAgentRuntime.DelegationResult::success),
                "cancelled sub-agents must not complete successfully");
        assertTrue(results.stream().allMatch(r -> "CANCELLED".equals(r.state())),
                results.toString());
    }
}
