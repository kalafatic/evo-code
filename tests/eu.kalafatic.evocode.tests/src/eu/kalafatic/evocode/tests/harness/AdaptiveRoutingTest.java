package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.routing.AdaptiveModelSelector;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.config.runtime.RuntimeCapabilities;
import eu.kalafatic.evocode.config.runtime.RuntimeInfo;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistration;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistry;
import eu.kalafatic.evocode.config.runtime.RuntimeStatus;
import eu.kalafatic.evocode.config.runtime.RuntimeType;
import eu.kalafatic.evocode.config.runtime.StreamHandle;
import eu.kalafatic.evocode.config.runtime.StreamListener;
import eu.kalafatic.evocode.config.runtime.StreamResult;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.ModelPerformance;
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
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteModelPerformanceService;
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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Scenario G: ModelPerformance influences AUTOMATIC model/provider selection in the
 * unconfigured fallback path — observed success history overrides the default-runtime-first
 * ordering. Explicit overrides remain unaffected (covered by RuntimeOverrideTest).
 */
class AdaptiveRoutingTest {

    @TempDir
    Path temp;

    @Test
    void fallbackPrefersBetterPerformingModelOverDefaultRuntime() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaces = new InMemoryWorkspaceService(bus);
        Workspace workspace = workspaces.createWorkspace("ar", WorkspaceMode.LOCAL,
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

        TwoRuntimeRegistry runtimes = new TwoRuntimeRegistry();
        DefaultModelRouter router = new DefaultModelRouter();
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(runtimes, toolEngine, registry,
                new ContextEngine(ops), sessions);

        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("perf.db"));
        new SchemaMigrationService(db).migrate();
        SqliteModelPerformanceService perf = new SqliteModelPerformanceService(db);
        for (int i = 0; i < 3; i++) {
            perf.record(sample("a", "model-a", false));
            perf.record(sample("b", "model-b", true));
        }

        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), runtimes, router, ops, null, agentEngine, loop,
                new ChangeManager(ops), bus);
        executor.setAdaptiveModelSelector(new AdaptiveModelSelector(() -> perf));

        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "g", workspace.id(), null, null, null, null));
        executor.submit(session.getId(), "perform the task");
        for (int i = 0; i < 200; i++) {
            if (sessions.getSession(session.getId()).orElseThrow().getState().isTerminal()) {
                break;
            }
            Thread.sleep(50);
        }
        assertEquals(SessionState.COMPLETED, sessions.getSession(session.getId())
                .orElseThrow().getState());
        assertEquals("b", runtimes.lastStreamedProvider.get(),
                "the better-performing model must win over the default runtime");
        assertEquals("model-b", runtimes.lastStreamedModel.get());
    }

    private static ModelPerformance sample(String provider, String model, boolean success) {
        return new ModelPerformance(UUID.randomUUID().toString(), provider, model, "s1",
                "r", "MAIN", success, null, 200, 1, "", Instant.now());
    }

    /** Minimal runtime registry: two runtimes each publishing one known-usable model. */
    private static final class TwoRuntimeRegistry implements RuntimeRegistry, ProviderRegistry {
        final AtomicReference<String> lastStreamedProvider = new AtomicReference<>();
        final AtomicReference<String> lastStreamedModel = new AtomicReference<>();

        private final List<RuntimeInfo> infos = List.of(
                info("a", true),
                info("b", false));

        private static RuntimeInfo info(String id, boolean defaultRuntime) {
            return new RuntimeInfo(id, id, RuntimeType.ENR, "http://127.0.0.1:1", true,
                    defaultRuntime, true, RuntimeCapabilities.none(), RuntimeStatus.unknown(),
                    Map.of(), -1);
        }

        @Override
        public List<RuntimeInfo> runtimes() {
            return infos;
        }

        @Override
        public Optional<RuntimeInfo> info(String id) {
            return infos.stream().filter(i -> i.id().equals(id)).findFirst();
        }

        @Override
        public Optional<RuntimeInfo> defaultRuntime() {
            return infos.stream().filter(RuntimeInfo::defaultRuntime).findFirst();
        }

        @Override
        public List<ModelDefinition> listModels(String id) {
            return List.of(new ModelDefinition("model-" + id, "model-" + id, id, 262144,
                    true, 0, "", false, Set.of()));
        }

        @Override
        public StreamHandle stream(String providerId, ChatRequest request,
                                   StreamListener listener) {
            lastStreamedProvider.set(providerId);
            lastStreamedModel.set(request.model());
            listener.onToken("done");
            listener.onComplete(new StreamResult(new ChatResponse("done", "stop", 1, 1),
                    false, null));
            return StreamHandle.noop();
        }

        @Override
        public Optional<String> defaultModel() {
            return Optional.empty();
        }

        @Override
        public boolean isEnabled(String providerId) {
            return info(providerId).isPresent();
        }

        @Override
        public boolean isRegistered(String id) {
            return info(id).isPresent();
        }

        @Override
        public Optional<LlmProvider> find(String providerId) {
            if (info(providerId).isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new LlmProvider() {
                @Override
                public String providerId() {
                    return providerId;
                }

                @Override
                public String displayName() {
                    return providerId;
                }

                @Override
                public String baseUrl() {
                    return "http://127.0.0.1:1";
                }

                @Override
                public boolean isLocal() {
                    return true;
                }

                @Override
                public List<ModelDefinition> listModels() {
                    return TwoRuntimeRegistry.this.listModels(providerId);
                }

                @Override
                public ConnectionTestResult testConnection() {
                    return ConnectionTestResult.error("stub");
                }

                @Override
                public ChatResponse complete(ChatRequest request) {
                    return new ChatResponse("", "stop", 0, 0);
                }
            });
        }

        @Override
        public void register(RuntimeRegistration registration) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void register(LlmProvider provider) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void unregister(String id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void update(RuntimeRegistration registration) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setEnabled(String id, boolean enabled) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setDefault(String id, String defaultModelId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<LlmProvider> providers() {
            return List.of();
        }

        @Override
        public List<ModelDefinition> listAllModels() {
            return List.of();
        }

        @Override
        public ConnectionTestResult testConnection(String providerId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChatResponse complete(String providerId, ChatRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ModelDefinition loadModel(String id, String modelId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ModelDefinition unloadModel(String id, String modelId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ModelDefinition pullModel(String id, String modelId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RuntimeStatus runtimeStatus(String id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, String> credentialState(String id) {
            return Map.of();
        }
    }
}
