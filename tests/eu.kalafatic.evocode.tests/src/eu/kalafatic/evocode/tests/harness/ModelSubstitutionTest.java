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
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Provider/model intelligence (Scenario I): when the auto-resolved provider becomes
 * unavailable, the harness substitutes another enabled provider (recording the decision and
 * event) rather than silently failing — while explicit user selections still fail fast.
 */
class ModelSubstitutionTest {

    @TempDir
    Path temp;

    /** A provider whose connection test always fails (a provider that "became unavailable"). */
    static final class UnavailableProvider implements LlmProvider {
        @Override
        public String providerId() {
            return "primary";
        }

        @Override
        public String displayName() {
            return "Unavailable";
        }

        @Override
        public String baseUrl() {
            return "fake://down";
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("primary-model", "Primary", "primary",
                    4096, true));
        }

        @Override
        public ConnectionTestResult testConnection() {
            return ConnectionTestResult.error("primary is down");
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            throw new eu.kalafatic.evocode.config.provider.ProviderException(
                    "primary is unreachable");
        }
    }

    @Test
    void unavailableProviderIsSubstituted() throws Exception {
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

        List<EvoCodeEvent> substitutions = new CopyOnWriteArrayList<>();
        bus.subscribe(e -> e.type() == EvoCodeEventType.PROVIDER_SUBSTITUTED,
                substitutions::add);

        DefaultToolRegistry registry = new DefaultToolRegistry();
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);
        ContextEngine contextEngine = new ContextEngine(ops);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new UnavailableProvider());
        providers.register(FakeLlmProvider.withId("backup", "{\"final\":\"done\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("primary", "primary-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, contextEngine, sessions);
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine, loop,
                new ChangeManager(ops), bus);
        SqliteProcessService processes = new SqliteProcessService(db);
        executor.setProcessSupplier(() -> processes);

        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "sub", workspace.id(), null, null, null, null));
        executor.submit(session.getId(), "do something");

        for (int i = 0; i < 200; i++) {
            if (sessions.getSession(session.getId()).orElseThrow().getState().isTerminal()) {
                break;
            }
            Thread.sleep(50);
        }
        assertEquals(SessionState.COMPLETED, sessions.getSession(session.getId())
                .orElseThrow().getState());

        // The implementer actually ran on the substitute provider, not the dead one.
        var runs = agentEngine.runsOf(session.getId());
        assertTrue(runs.stream().anyMatch(r -> "backup".equals(r.providerId())),
                runs.toString());
        assertEquals(1, substitutions.size(), "PROVIDER_SUBSTITUTED event expected");

        // The substitution is recorded as a durable process decision.
        var process = processes.getProcess(session.getId()).orElseThrow();
        assertTrue(processes.decisionsOf(process.id()).stream()
                        .anyMatch(d -> d.kind().equals("PROVIDER_SUBSTITUTED")),
                processes.decisionsOf(process.id()).toString());
    }
}
