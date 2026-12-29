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
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.DelegateTaskTool;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase-4 lifecycle integrity: parent timeout while children execute, cancellation
 * propagation through nested delegation, child timeout visibility, duplicate active
 * delegation rejection, repeat continuation after timeout and terminal state reasons.
 */
class LifecycleTimeoutCancellationTest {

    @TempDir
    Path temp;

    private record Setup(DefaultProviderRegistry providers, DefaultModelRouter router,
                         SqliteSessionService sessions, SqliteDelegationService delegations,
                         SqliteWorkspaceService workspaces, Workspace workspace,
                         RepositoryOperations ops, ToolEngine toolEngine,
                         AgentEngine agentEngine, ToolCallingAgentLoop loop,
                         DefaultToolRegistry registry, SessionExecutor executor,
                         InMemoryEventBus bus) {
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("life.db"));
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
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        DefaultModelRouter router = new DefaultModelRouter();
        // Router defaults are updated by individual tests after registering providers.
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessions);
        MultiAgentRuntime runtime = new MultiAgentRuntime(providers, router, loop,
                agentEngine, bus, () -> sessions, () -> delegations, () -> toolEngine);
        registry.register(new DelegateTaskTool(runtime));
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine,
                loop, new ChangeManager(ops), bus);
        return new Setup(providers, router, sessions, delegations, workspaces, workspace,
                ops, toolEngine, agentEngine, loop, registry, executor, bus);
    }

    private String createSession(Setup s, String providerId, String modelId) {
        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "lifecycle", s.workspace().id(), providerId, modelId, AgentRole.MAIN, null));
        return session.getId();
    }

    private SessionState awaitTerminal(Setup s, String sessionId) throws Exception {
        for (int i = 0; i < 300; i++) {
            SessionState state = s.sessions().getSession(sessionId).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                return state;
            }
            Thread.sleep(30);
        }
        return s.sessions().getSession(sessionId).orElseThrow().getState();
    }

    /** Slow provider ignoring interrupts for a bounded interval. */
    static final class SlowProvider implements LlmProvider {
        private final String id;
        private final long sleepMs;
        final AtomicInteger calls = new AtomicInteger();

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
            return List.of(new ModelDefinition("fake-model", "fake", id, 4096, true));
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
                    Thread.sleep(Math.min(100, Math.max(1, deadline
                            - System.currentTimeMillis())));
                } catch (InterruptedException e) {
                    Thread.interrupted();
                }
            }
            return new ChatResponse("{\"final\":\"slow done\"}", "stop", 1, 1);
        }
    }

    @Test
    void parentTimesOutWhileChildIsExecutingAndChildBecomesTerminal() throws Exception {
        Setup s = setUp();
        s.providers().register(FakeLlmProvider.withId("parent-provider",
                "{\"tool\":\"delegate_task\",\"arguments\":{\"task\":\"slow child\","
                        + "\"role\":\"ANALYZER\",\"providerId\":\"slow\","
                        + "\"modelId\":\"fake-model\"}}",
                "{\"final\":\"parent done\"}"));
        s.providers().register(new SlowProvider("slow", 1500));
        s.router().setDefaultModel("parent-provider", "fake-model");
        String sessionId = createSession(s, "parent-provider", "fake-model");
        s.executor().setExecutionTimeoutSeconds(1);
        long start = System.currentTimeMillis();
        s.executor().submit(sessionId, "delegate slow child");
        SessionState state = awaitTerminal(s, sessionId);
        long elapsed = System.currentTimeMillis() - start;

        assertEquals(SessionState.FAILED, state);
        assertTrue(elapsed < 5000, "timeout must bound parent execution: " + elapsed);
        assertTrue(s.sessions().listMessages(sessionId).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Execution timed out after 1s")),
                "timeout reason must be durably recorded");
        var delegations = s.delegations().listBySession(sessionId);
        assertFalse(delegations.isEmpty(), "delegation record expected");
        assertTrue(delegations.stream().noneMatch(d -> Delegation.QUEUED.equals(d.state())
                        || Delegation.RUNNING.equals(d.state())),
                "no active delegation may remain after parent timeout: " + delegations);
        assertTrue(delegations.stream().anyMatch(d -> Delegation.CANCELLED.equals(d.state())
                        || Delegation.FAILED.equals(d.state())), delegations.toString());
        assertFalse(s.executor().isExecuting(sessionId));
    }

    @Test
    void parentCancellationPropagatesToActiveChildAndRecordsReason() throws Exception {
        Setup s = setUp();
        s.providers().register(FakeLlmProvider.withId("parent-provider",
                "{\"tool\":\"delegate_task\",\"arguments\":{\"task\":\"slow child\","
                        + "\"role\":\"ANALYZER\",\"providerId\":\"slow\","
                        + "\"modelId\":\"fake-model\"}}",
                "{\"final\":\"parent done\"}"));
        s.providers().register(new SlowProvider("slow", 1500));
        s.router().setDefaultModel("parent-provider", "fake-model");
        String sessionId = createSession(s, "parent-provider", "fake-model");
        s.executor().submit(sessionId, "delegate slow child");
        Thread.sleep(200);
        s.executor().cancel(sessionId);
        SessionState state = awaitTerminal(s, sessionId);
        assertEquals(SessionState.CANCELLED, state);
        assertTrue(s.sessions().listMessages(sessionId).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Execution cancelled")),
                "cancellation reason must be durably recorded");
        var delegations = s.delegations().listBySession(sessionId);
        assertTrue(delegations.stream().noneMatch(d -> Delegation.QUEUED.equals(d.state())
                        || Delegation.RUNNING.equals(d.state())), delegations.toString());
        assertTrue(delegations.stream().allMatch(d -> Delegation.CANCELLED.equals(d.state())),
                delegations.toString());
        assertFalse(s.executor().isExecuting(sessionId));
        // Cancellation is idempotent.
        s.executor().cancel(sessionId);
    }

    @Test
    void nestedDelegationCancellationPropagatesThroughHierarchy() throws Exception {
        Setup s = setUp();
        s.providers().register(FakeLlmProvider.withId("child-provider",
                "{\"tool\":\"delegate_task\",\"arguments\":{\"task\":\"grandchild slow\","
                        + "\"role\":\"ANALYZER\",\"providerId\":\"slow\","
                        + "\"modelId\":\"fake-model\"}}",
                "{\"final\":\"child done\"}"));
        s.providers().register(new SlowProvider("slow", 1500));
        s.router().setDefaultModel("child-provider", "fake-model");
        String sessionId = createSession(s, "child-provider", "fake-model");
        s.sessions().transition(sessionId, SessionState.RUNNING);
        MultiAgentRuntime runtime = new MultiAgentRuntime(s.providers(), s.router(),
                s.loop(), s.agentEngine(), s.bus(), () -> s.sessions(),
                () -> s.delegations(), () -> s.toolEngine());
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicReference<List<MultiAgentRuntime.DelegationResult>> resultsRef =
                new AtomicReference<>();
        var context = new MultiAgentRuntime.Context() {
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
                return cancelled::get;
            }

            @Override
            public String parentRunId() {
                return "parent-run";
            }
        };
        Thread worker = new Thread(() -> resultsRef.set(runtime.run(List.of(
                new MultiAgentRuntime.SubTask("nested-parent", "delegate grandchild",
                        AgentRole.ANALYZER, "child-provider", "fake-model",
                        List.of(), List.of())), context)));
        worker.start();
        Thread.sleep(250);
        cancelled.set(true);
        worker.join(6000);
        assertFalse(worker.isAlive(), "nested cancellation must complete promptly");
        var results = resultsRef.get();
        assertTrue(results != null && !results.isEmpty());
        assertTrue(results.stream().noneMatch(MultiAgentRuntime.DelegationResult::success),
                results.toString());
        var delegations = s.delegations().listBySession(sessionId);
        assertTrue(delegations.size() >= 2,
                "hierarchy must contain parent and grandchild delegation records: "
                        + delegations);
        assertTrue(delegations.stream().noneMatch(d -> Delegation.QUEUED.equals(d.state())
                        || Delegation.RUNNING.equals(d.state())), delegations.toString());
        assertTrue(delegations.stream().allMatch(d -> Delegation.CANCELLED.equals(d.state())
                        || Delegation.FAILED.equals(d.state())), delegations.toString());
    }

    @Test
    void repeatedContinuationAfterTimeoutSucceedsInSameSession() throws Exception {
        Setup s = setUp();
        AtomicInteger calls = new AtomicInteger();
        s.providers().register(new LlmProvider() {
            @Override
            public String providerId() {
                return "recover";
            }

            @Override
            public String displayName() {
                return "recover";
            }

            @Override
            public String baseUrl() {
                return "fake://recover";
            }

            @Override
            public boolean isLocal() {
                return true;
            }

            @Override
            public List<ModelDefinition> listModels() {
                return List.of(new ModelDefinition("fake-model", "fake", "recover",
                        4096, true));
            }

            @Override
            public ConnectionTestResult testConnection() {
                return ConnectionTestResult.ok("ok");
            }

            @Override
            public ChatResponse complete(ChatRequest request) {
                if (calls.incrementAndGet() == 1) {
                    long deadline = System.currentTimeMillis() + 1500;
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            Thread.sleep(Math.min(100, Math.max(1, deadline
                                    - System.currentTimeMillis())));
                        } catch (InterruptedException e) {
                            Thread.interrupted();
                        }
                    }
                }
                return new ChatResponse("{\"final\":\"recovered answer\"}", "stop", 1, 1);
            }
        });
        s.router().setDefaultModel("recover", "fake-model");
        String sessionId = createSession(s, "recover", "fake-model");
        s.executor().setExecutionTimeoutSeconds(1);
        s.executor().submit(sessionId, "first run times out");
        assertEquals(SessionState.FAILED, awaitTerminal(s, sessionId));
        assertTrue(s.sessions().listMessages(sessionId).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Execution timed out after 1s")),
                "timeout reason expected");
        // Retry the same session after the timeout: continuation must succeed.
        s.executor().setExecutionTimeoutSeconds(10);
        s.executor().submit(sessionId, "retry after timeout");
        assertEquals(SessionState.COMPLETED, awaitTerminal(s, sessionId));
        assertTrue(s.sessions().listMessages(sessionId).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Explicit continuation of FAILED")),
                "retry after timeout must be explicit");
    }

    @Test
    void duplicateDelegationDuringActiveExecutionIsRejected() throws Exception {
        Setup s = setUp();
        SlowProvider slow = new SlowProvider("slow", 1400);
        s.providers().register(slow);
        s.router().setDefaultModel("slow", "fake-model");
        String sessionId = createSession(s, "slow", "fake-model");
        s.sessions().transition(sessionId, SessionState.RUNNING);
        MultiAgentRuntime runtime = new MultiAgentRuntime(s.providers(), s.router(),
                s.loop(), s.agentEngine(), s.bus(), () -> s.sessions(),
                () -> s.delegations(), () -> s.toolEngine());
        var context = new MultiAgentRuntime.Context() {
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
        var tasks = List.of(new MultiAgentRuntime.SubTask("dup-active", "slow work",
                AgentRole.ANALYZER, "slow", "fake-model", List.of(), List.of()));
        AtomicReference<List<MultiAgentRuntime.DelegationResult>> first =
                new AtomicReference<>();
        Thread worker = new Thread(() -> first.set(runtime.run(tasks, context)));
        worker.start();
        Thread.sleep(200);
        var second = runtime.run(tasks, context);
        assertEquals(1, second.size());
        assertFalse(second.get(0).success());
        assertTrue(second.get(0).error() != null
                && second.get(0).error().contains("Duplicate delegation"),
                String.valueOf(second.get(0).error()));
        worker.join(6000);
        assertTrue(first.get() != null && first.get().get(0).success(),
                String.valueOf(first.get()));
        assertEquals(1, slow.calls.get(), "duplicate active delegation must not execute");
        assertEquals(1, s.delegations().listBySession(sessionId).size(),
                "duplicate active delegation must not create another record");
    }
}
