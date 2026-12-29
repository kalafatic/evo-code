package eu.kalafatic.evocode.tests.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.core.config.CoreConfiguration;
import eu.kalafatic.evocode.core.config.InMemoryConfigurationService;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.lifecycle.DefaultEvoCodeLifecycle;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.port.PortAllocator;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.ShellTool;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Concurrent mutating tool calls on one session must not race on the
 * CREATED/SUSPENDED -> RUNNING -> SUSPENDED state transitions (regression: 4 of 5
 * parallel shell calls returned HTTP 409 "Invalid session transition").
 */
class ConcurrentToolExecutionTest {

    @TempDir
    Path temp;

    private EvoCodeHttpServer server;
    private String baseUrl;
    private HttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private InMemorySessionService sessionService;
    private String sessionId;

    @BeforeEach
    void setUp() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaceService = new InMemoryWorkspaceService(bus);
        var workspace = workspaceService.createWorkspace("concurrent", WorkspaceMode.LOCAL,
                root.toString());
        sessionService = new InMemorySessionService(bus, workspaceService);
        var session = sessionService.createSession(
                new eu.kalafatic.evocode.core.service.SessionService.CreateSessionRequest(
                        "concurrent", workspace.id(), "fake", "fake-model", null, null));
        sessionId = session.getId();

        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new ShellTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        DefaultEvoCodeLifecycle lifecycle = new DefaultEvoCodeLifecycle();
        lifecycle.startAll();
        InMemoryConfigurationService configuration =
                new InMemoryConfigurationService(CoreConfiguration.defaults(temp));
        EvoCodeApi api = new EvoCodeApi(() -> sessionService, () -> workspaceService,
                InMemoryReviewService::new, providers, registry, null, lifecycle,
                configuration, bus, () -> toolEngine, () -> null, () -> null);
        int port = PortAllocator.allocate(49500, 200);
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

    @Test
    void fiveConcurrentMutatingToolCallsOnOneSessionSucceed() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            for (int round = 0; round < 2; round++) {
                List<Callable<HttpResponse<String>>> tasks = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    int index = round * 10 + i;
                    String body = "{\"sessionId\":\"" + sessionId
                            + "\",\"command\":\"printf job" + index + "\"}";
                    tasks.add(() -> client.send(HttpRequest.newBuilder(
                                    URI.create(baseUrl + "/api/v1/tools/shell/execute"))
                            .timeout(Duration.ofSeconds(30))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                            HttpResponse.BodyHandlers.ofString()));
                }
                List<Future<HttpResponse<String>>> futures = pool.invokeAll(tasks);
                for (Future<HttpResponse<String>> future : futures) {
                    HttpResponse<String> response = future.get();
                    assertEquals(200, response.statusCode(),
                            "round " + round + " body=" + response.body());
                    JsonNode json = mapper.readTree(response.body());
                    assertTrue(json.path("result").path("success").asBoolean(),
                            "round " + round + " body=" + response.body());
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals("SUSPENDED",
                sessionService.getSession(sessionId).orElseThrow().getState().name());
    }
}
