package eu.kalafatic.evocode.tests.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.core.config.CoreConfiguration;
import eu.kalafatic.evocode.core.config.InMemoryConfigurationService;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.lifecycle.DefaultEvoCodeLifecycle;
import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.model.Handoff;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.port.PortAllocator;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteBuildResultService;
import eu.kalafatic.evocode.persistence.service.SqliteHandoffService;
import eu.kalafatic.evocode.persistence.service.SqliteProcessService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.server.EvoCodeApi;
import eu.kalafatic.evocode.server.EvoCodeHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Process-intelligence observability: the persisted process, strategies, decisions,
 * handoffs and build/test evidence are exposed over the HTTP API, so clients can inspect
 * the engineering state rather than reconstructing it from chat messages.
 */
@SuppressWarnings("restriction")
class ProcessObservabilityApiTest {

    @TempDir
    Path temp;

    private EvoCodeHttpServer server;
    private String baseUrl;
    private HttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private String sessionId;

    @BeforeEach
    void setUp() throws Exception {
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("obs.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        var workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                temp.resolve("ws").toString());
        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "obs", workspace.id(), null, null, null, null));
        sessionId = session.getId();

        // Seed the durable stores that the observability endpoints read.
        SqliteProcessService processes = new SqliteProcessService(db);
        var process = processes.ensureProcess(sessionId, "Refactor UserService");
        processes.recordStrategy(process.id(), null, "Strategy A", "direct", "EXECUTING");
        processes.recordDecision(process.id(), sessionId, "STRATEGY_SELECTED",
                "chose A", "small repo", "Strategy B");
        SqliteHandoffService handoffs = new SqliteHandoffService(db);
        handoffs.record(new Handoff("h1", sessionId, process.id(), "ar1", "Refactor",
                "RUNNING", "renamed method", null, null, "UserService.java", null, null,
                "evaluate", Instant.now()));
        SqliteBuildResultService builds = new SqliteBuildResultService(db);
        builds.record(new BuildResult("b1", sessionId, "r1", "ar1", null, "BUILD",
                "mvn -B verify", "/repo", "SUCCESS", 0, null, null, null, "ok",
                Instant.now(), Instant.now()));

        DefaultEvoCodeLifecycle lifecycle = new DefaultEvoCodeLifecycle();
        lifecycle.startAll();
        InMemoryConfigurationService configuration =
                new InMemoryConfigurationService(CoreConfiguration.defaults(temp));
        EvoCodeApi api = new EvoCodeApi(() -> sessions, () -> workspaces,
                InMemoryReviewService::new, new DefaultProviderRegistry(),
                new DefaultToolRegistry(), null, lifecycle, configuration, bus);
        api.setProcessSupplier(() -> processes);
        api.setHandoffSupplier(() -> handoffs);
        api.setBuildResultSupplier(() -> builds);

        int port = PortAllocator.allocate(49300, 100);
        server = new EvoCodeHttpServer("127.0.0.1", port, api);
        server.start(5000, false);
        baseUrl = "http://127.0.0.1:" + port;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    private JsonNode get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20)).GET().build();
        HttpResponse<String> response = client.send(request,
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "GET " + path + " -> " + response.body());
        return mapper.readTree(response.body());
    }

    @Test
    void exposesProcessIntelligenceOverHttp() throws Exception {
        var process = get("/api/v1/sessions/" + sessionId + "/process");
        assertEquals("Refactor UserService", process.path("goal").asText());

        var strategies = get("/api/v1/sessions/" + sessionId + "/strategies");
        assertEquals(1, strategies.size());
        assertEquals("Strategy A", strategies.get(0).path("name").asText());

        var decisions = get("/api/v1/sessions/" + sessionId + "/decisions");
        assertEquals(1, decisions.size());
        assertEquals("STRATEGY_SELECTED", decisions.get(0).path("kind").asText());

        var handoffs = get("/api/v1/sessions/" + sessionId + "/handoffs");
        assertEquals(1, handoffs.size());
        assertTrue(handoffs.get(0).path("modifiedFiles").asText()
                .contains("UserService.java"));

        var builds = get("/api/v1/sessions/" + sessionId + "/builds");
        assertEquals(1, builds.size());
        assertEquals("SUCCESS", builds.get(0).path("outcome").asText());
    }
}
