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
import eu.kalafatic.evocode.harness.tools.ListFilesTool;
import eu.kalafatic.evocode.harness.tools.ReadFileTool;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end parent-child orchestration chain:
 * ARCHITECT -> BUILD -> TESTER -> REVIEWER -> ARCHITECT. Dependencies enforce order, the
 * parent waits for real child completion/results, BUILD performs the only write, and
 * TESTER/REVIEWER remain read-only.
 */
class OrchestrationWorkflowTest {

    @TempDir
    Path temp;

    private static final class RecordingProvider implements LlmProvider {
        private final String id;
        private final String label;
        private final List<String> order;
        private final Deque<String> responses = new ArrayDeque<>();

        RecordingProvider(String id, String label, List<String> order, String... script) {
            this.id = id;
            this.label = label;
            this.order = order;
            for (String response : script) {
                responses.addLast(response);
            }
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
            return List.of(new ModelDefinition("model-" + id, id, id, 4096, true));
        }

        @Override
        public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            order.add(label);
            String response = responses.size() > 1 ? responses.removeFirst()
                    : responses.peekFirst();
            return new ChatResponse(response == null ? "{\"final\":\"done\"}" : response,
                    "stop", 1, 1);
        }
    }

    @Test
    void architectBuildTesterReviewerArchitectChainCompletesWithReadOnlyVerification()
            throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("chain.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        SqliteDelegationService delegations = new SqliteDelegationService(db);
        Workspace workspace = workspaces.createWorkspace("chain", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);

        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new ListFilesTool());
        registry.register(new ReadFileTool());
        registry.register(new WriteFileTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);

        List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new RecordingProvider("arch", "ARCHITECT-plan", order,
                "{\"tool\":\"list_files\",\"arguments\":{\"path\":\"project\"}}",
                "{\"final\":\"architecture plan\"}"));
        providers.register(new RecordingProvider("build", "BUILD", order,
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Feature.java\","
                        + "\"content\":\"public class Feature { public int value() { return 42; } }\"}}",
                "{\"final\":\"implemented Feature.java\"}"));
        providers.register(new RecordingProvider("test", "TESTER", order,
                "{\"tool\":\"read_file\",\"arguments\":{\"path\":\"project/src/Feature.java\"}}",
                "{\"final\":\"tests pass\"}"));
        providers.register(new RecordingProvider("review", "REVIEWER", order,
                "{\"tool\":\"read_file\",\"arguments\":{\"path\":\"project/src/Feature.java\"}}",
                "{\"final\":\"review accepted\"}"));
        providers.register(new RecordingProvider("arch2", "ARCHITECT-final", order,
                "{\"tool\":\"read_file\",\"arguments\":{\"path\":\"project/src/Feature.java\"}}",
                "{\"final\":\"final acceptance\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("arch", "model-arch");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessions);
        MultiAgentRuntime runtime = new MultiAgentRuntime(providers, router, loop,
                agentEngine, bus, () -> sessions, () -> delegations, () -> toolEngine);

        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "chain", workspace.id(), "arch", "model-arch", AgentRole.ARCHITECT, null));
        sessions.transition(session.getId(), SessionState.RUNNING);
        var context = new MultiAgentRuntime.Context() {
            @Override
            public eu.kalafatic.evocode.core.model.Session session() {
                return sessions.getSession(session.getId()).orElseThrow();
            }

            @Override
            public Workspace workspace() {
                return workspace;
            }

            @Override
            public RepositoryOperations repositories() {
                return ops;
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
                return "parent-architect-run";
            }
        };

        List<MultiAgentRuntime.SubTask> tasks = List.of(
                new MultiAgentRuntime.SubTask("plan", "analyze project and plan",
                        AgentRole.ARCHITECT, "arch", "model-arch", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("build", "implement Feature.java",
                        AgentRole.BUILD, "build", "model-build",
                        List.of("plan"), List.of()),
                new MultiAgentRuntime.SubTask("test", "verify Feature.java",
                        AgentRole.TESTER, "test", "model-test",
                        List.of("build"), List.of()),
                new MultiAgentRuntime.SubTask("review", "review Feature.java",
                        AgentRole.REVIEWER, "review", "model-review",
                        List.of("test"), List.of()),
                new MultiAgentRuntime.SubTask("accept", "final acceptance decision",
                        AgentRole.ARCHITECT, "arch2", "model-arch2",
                        List.of("review"), List.of()));
        var results = runtime.run(tasks, context);

        assertEquals(5, results.size(), results.toString());
        assertTrue(results.stream().allMatch(MultiAgentRuntime.DelegationResult::success),
                results.toString());
        List<String> groupedOrder = new ArrayList<>();
        for (String label : order) {
            if (groupedOrder.isEmpty()
                    || !groupedOrder.get(groupedOrder.size() - 1).equals(label)) {
                groupedOrder.add(label);
            }
        }
        assertEquals(List.of("ARCHITECT-plan", "BUILD", "TESTER", "REVIEWER",
                "ARCHITECT-final"), groupedOrder,
                "dependency chain must execute ARCHITECT -> BUILD -> TESTER -> REVIEWER -> ARCHITECT");
        assertEquals("final acceptance", results.get(4).summary());
        Path feature = repoDir.resolve("src/Feature.java");
        assertTrue(Files.exists(feature), "BUILD must have produced the implementation");
        assertTrue(Files.readString(feature).contains("return 42"));

        String buildRunId = results.get(1).runId();
        assertTrue(toolEngine.callsOf(session.getId()).stream()
                        .filter(call -> call.toolName().equals("write_file"))
                        .allMatch(call -> buildRunId != null
                                && buildRunId.equals(call.agentRunId())),
                "only BUILD may write files; TESTER/REVIEWER/ARCHITECT are read-only");
        assertEquals(1, toolEngine.callsOf(session.getId()).stream()
                .filter(call -> call.toolName().equals("write_file")).count());
        String testerRunId = results.get(2).runId();
        String reviewerRunId = results.get(3).runId();
        assertTrue(toolEngine.callsOf(session.getId()).stream()
                .filter(call -> testerRunId != null
                        && testerRunId.equals(call.agentRunId())
                        || reviewerRunId != null
                        && reviewerRunId.equals(call.agentRunId()))
                .allMatch(call -> !call.toolName().equals("write_file")),
                "TESTER/REVIEWER must never issue write_file");
        assertEquals(5, delegations.listByParent("parent-architect-run").size());
        assertTrue(delegations.listByParent("parent-architect-run").stream()
                .allMatch(d -> "COMPLETED".equals(d.state())));
    }
}
