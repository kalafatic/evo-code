package eu.kalafatic.evocode.tests.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.config.CoreConfiguration;
import eu.kalafatic.evocode.core.config.InMemoryConfigurationService;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.lifecycle.DefaultEvoCodeLifecycle;
import eu.kalafatic.evocode.core.model.Delegation;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.port.PortAllocator;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.DelegateTaskTool;
import eu.kalafatic.evocode.harness.tools.ListFilesTool;
import eu.kalafatic.evocode.harness.tools.ShellTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteDelegationService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import eu.kalafatic.evocode.server.EvoCodeApi;
import eu.kalafatic.evocode.server.EvoCodeHttpServer;
import eu.kalafatic.evocode.tests.harness.FakeLlmProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression for the parent-session deadlock and stale QUEUED delegation record:
 * executing delegate_task through the HTTP API must not hold the session mutation
 * lock across child execution. The child appends to the same SQLite session, returns
 * its real result to the parent, the durable delegation reaches COMPLETED, and the
 * same session remains usable afterwards.
 */
class DelegationHttpLockTest {

    @TempDir
    Path temp;

    private EvoCodeHttpServer server;
    private String baseUrl;
    private HttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private SqliteSessionService sessionService;
    private SqliteDelegationService delegationService;
    private String sessionId;

    @BeforeEach
    void setUp() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("d.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        sessionService = new SqliteSessionService(db, bus, workspaces);
        delegationService = new SqliteDelegationService(db);
        var workspace = workspaces.createWorkspace("http-delegation", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(FakeLlmProvider.withId("fake", "{\"final\":\"child done\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new ListFilesTool());
        registry.register(new ShellTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessionService);
        MultiAgentRuntime runtime = new MultiAgentRuntime(providers, router, loop,
                agentEngine, bus, () -> sessionService, () -> delegationService,
                () -> toolEngine);
        registry.register(new DelegateTaskTool(runtime));

        DefaultEvoCodeLifecycle lifecycle = new DefaultEvoCodeLifecycle();
        lifecycle.startAll();
        InMemoryConfigurationService configuration =
                new InMemoryConfigurationService(CoreConfiguration.defaults(temp));
        EvoCodeApi api = new EvoCodeApi(() -> sessionService, () -> workspaces,
                InMemoryReviewService::new, providers, registry, null, lifecycle,
                configuration, bus, () -> toolEngine, () -> ops, () -> null);
        int port = PortAllocator.allocate(49600, 200);
        server = new EvoCodeHttpServer("127.0.0.1", port, api);
        server.start(5000, false);
        baseUrl = "http://127.0.0.1:" + port;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "delegate-http", workspace.id(), "fake", "fake-model", null, null));
        sessionId = session.getId();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void delegateTaskReturnsChildResultWithoutSessionDeadlockAndCompletesRecord()
            throws Exception {
        String body = "{\"sessionId\":\"" + sessionId + "\","
                + "\"task\":\"inspect project\",\"role\":\"ANALYZER\","
                + "\"providerId\":\"fake\",\"modelId\":\"fake-model\"}";
        long started = System.currentTimeMillis();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/api/v1/tools/delegate_task/execute"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        long elapsed = System.currentTimeMillis() - started;
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(elapsed < 10_000, "delegate_task must not deadlock: " + elapsed + "ms");
        JsonNode json = mapper.readTree(response.body());
        assertEquals("COMPLETED", json.path("toolCall").path("state").asText(),
                response.body());
        assertTrue(json.path("result").path("success").asBoolean(), response.body());
        assertEquals("child done",
                json.path("result").path("output").path("summary").asText(),
                response.body());

        var delegations = delegationService.listBySession(sessionId);
        assertEquals(1, delegations.size(), delegations.toString());
        assertEquals(Delegation.COMPLETED, delegations.get(0).state());
        assertTrue(delegations.get(0).agentRunId() != null
                && !delegations.get(0).agentRunId().isBlank());
        assertEquals("SUSPENDED",
                sessionService.getSession(sessionId).orElseThrow().getState().name());

        // The same session remains usable after delegation: follow-up tool call succeeds.
        String followUp = "{\"sessionId\":\"" + sessionId + "\",\"path\":\"project\"}";
        HttpResponse<String> second = client.send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/api/v1/tools/list_files/execute"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(followUp)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, second.statusCode(), second.body());
        JsonNode secondJson = mapper.readTree(second.body());
        assertTrue(secondJson.path("result").path("success").asBoolean(), second.body());
        assertEquals("SUSPENDED",
                sessionService.getSession(sessionId).orElseThrow().getState().name());
    }

    @Test
    void stringifiedTasksArrayIsParsedAndDelegated() throws Exception {
        String tasks = "[{\\\"id\\\":\\\"s1\\\",\\\"task\\\":\\\"one task\\\","
                + "\\\"role\\\":\\\"ANALYZER\\\",\\\"providerId\\\":\\\"fake\\\","
                + "\\\"modelId\\\":\\\"fake-model\\\"}]";
        String body = "{\"sessionId\":\"" + sessionId + "\",\"tasks\":\"" + tasks + "\"}";
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/api/v1/tools/delegate_task/execute"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        JsonNode json = mapper.readTree(response.body());
        assertTrue(json.path("result").path("success").asBoolean(), response.body());
        JsonNode output = json.path("result").path("output");
        assertEquals(1, output.path("count").asInt(), response.body());
        assertEquals("child done",
                output.path("results").get(0).path("summary").asText(), response.body());
        var delegations = delegationService.listBySession(sessionId);
        assertEquals(1, delegations.size(), delegations.toString());
        assertEquals(Delegation.COMPLETED, delegations.get(0).state());
    }
}
