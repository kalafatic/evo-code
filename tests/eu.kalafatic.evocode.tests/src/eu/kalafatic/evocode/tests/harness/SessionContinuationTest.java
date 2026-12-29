package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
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
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Explicit session continuation semantics: new, active (rejected), interrupted RUNNING
 * (recovered), suspended, retry and COMPLETED sessions use documented transitions; no
 * silently invalid transition occurs.
 */
class SessionContinuationTest {

    @TempDir
    Path temp;

    private record Setup(InMemorySessionService sessions, InMemoryWorkspaceService workspaces,
                         Workspace workspace, DefaultProviderRegistry providers,
                         DefaultModelRouter router, SessionExecutor executor,
                         AgentEngine agentEngine) {
    }

    private Setup setUp(LlmProvider provider) throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaces = new InMemoryWorkspaceService(bus);
        Workspace workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);
        InMemorySessionService sessions = new InMemorySessionService(bus, workspaces);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel(provider.providerId(), "fake-model");
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessions);
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine,
                loop, new ChangeManager(ops), bus);
        return new Setup(sessions, workspaces, workspace, providers, router, executor,
                agentEngine);
    }

    private String create(Setup s, SessionState target) {
        String providerId = s.providers().providers().get(0).providerId();
        var created = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "continuation", s.workspace().id(), providerId, "fake-model", null, null));
        if (target == SessionState.CREATED) {
            return created.getId();
        }
        s.sessions().transition(created.getId(), SessionState.RUNNING);
        if (target == SessionState.RUNNING) {
            return created.getId();
        }
        if (target == SessionState.COMPLETED) {
            s.sessions().transition(created.getId(), SessionState.COMPLETED);
        } else if (target == SessionState.FAILED) {
            s.sessions().transition(created.getId(), SessionState.FAILED);
        } else if (target == SessionState.SUSPENDED) {
            s.sessions().transition(created.getId(), SessionState.SUSPENDED);
        } else if (target == SessionState.ARCHIVED) {
            s.sessions().transition(created.getId(), SessionState.SUSPENDED);
            s.sessions().transition(created.getId(), SessionState.ARCHIVED);
        }
        return created.getId();
    }

    private SessionState awaitTerminal(Setup s, String sessionId) throws Exception {
        for (int i = 0; i < 200; i++) {
            SessionState state = s.sessions().getSession(sessionId).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                return state;
            }
            Thread.sleep(30);
        }
        return s.sessions().getSession(sessionId).orElseThrow().getState();
    }

    @Test
    void newCompletedSuspendedInterruptedAndRetrySessionsContinueExplicitly() throws Exception {
        Setup s = setUp(new FakeLlmProvider("{\"final\":\"answer\"}"));
        String sessionId = create(s, SessionState.CREATED);

        // New session.
        s.executor().submit(sessionId, "first task");
        assertEquals(SessionState.COMPLETED, awaitTerminal(s, sessionId));

        // COMPLETED session: explicit continuation in the same session.
        s.executor().submit(sessionId, "second task");
        assertEquals(SessionState.COMPLETED, awaitTerminal(s, sessionId));
        assertTrue(s.sessions().listMessages(sessionId).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Explicit continuation of COMPLETED")),
                "COMPLETED continuation must be explicit and recorded");
        assertEquals(2, s.agentEngine().runsOf(sessionId).size(),
                "continuation must start a new run in the same session");

        // Suspended session continues normally.
        String suspended = create(s, SessionState.SUSPENDED);
        s.executor().submit(suspended, "continue suspended");
        assertEquals(SessionState.COMPLETED, awaitTerminal(s, suspended));

        // Interrupted RUNNING (no active executor) is recovered explicitly.
        String interrupted = create(s, SessionState.RUNNING);
        s.executor().submit(interrupted, "recover interrupted");
        assertEquals(SessionState.COMPLETED, awaitTerminal(s, interrupted));
        assertTrue(s.sessions().listMessages(interrupted).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Recovered interrupted RUNNING")),
                "interrupted RUNNING recovery must be explicit");

        // FAILED/CANCELLED retry.
        String failed = create(s, SessionState.FAILED);
        s.executor().submit(failed, "retry failed");
        assertEquals(SessionState.COMPLETED, awaitTerminal(s, failed));
        assertTrue(s.sessions().listMessages(failed).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Explicit continuation of FAILED")),
                "retry of FAILED must be explicit");

        // Archived sessions cannot continue.
        String archived = create(s, SessionState.ARCHIVED);
        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> s.executor().submit(archived, "not allowed"));
        assertTrue(rejected.getMessage().contains("ARCHIVED"),
                rejected.getMessage());
        assertEquals(SessionState.ARCHIVED,
                s.sessions().getSession(archived).orElseThrow().getState());
    }

    /** Provider that blocks until released, to hold a session actively executing. */
    private static final class BlockingProvider implements LlmProvider {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public String providerId() {
            return "blocking";
        }

        @Override
        public String displayName() {
            return "blocking";
        }

        @Override
        public String baseUrl() {
            return "fake://blocking";
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("fake-model", "fake", "blocking", 4096, true));
        }

        @Override
        public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            entered.countDown();
            try {
                release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ChatResponse("{\"final\":\"released\"}", "stop", 1, 1);
        }
    }

    @Test
    void activeSessionRejectsConcurrentContinuation() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        Setup s = setUp(provider);
        String sessionId = create(s, SessionState.CREATED);
        // The blocking provider supports direct completion but the loop requests via
        // provider registry; ensure its model is discovered under its own provider id.
        s.executor().submit(sessionId, "active run");
        assertTrue(provider.entered.await(5, TimeUnit.SECONDS),
                "executor must enter provider completion; state="
                        + s.sessions().getSession(sessionId).orElseThrow().getState());
        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> s.executor().submit(sessionId, "concurrent run"));
        assertTrue(rejected.getMessage().contains("already executing"),
                rejected.getMessage());
        provider.release.countDown();
        assertEquals(SessionState.COMPLETED, awaitTerminal(s, sessionId));
    }
}
