package eu.kalafatic.evocode.tests.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.config.CoreConfiguration;
import eu.kalafatic.evocode.core.config.InMemoryConfigurationService;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.lifecycle.DefaultEvoCodeLifecycle;
import eu.kalafatic.evocode.core.port.PortAllocator;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationConfig;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationService;
import eu.kalafatic.evocode.harness.desktop.DesktopEnvironment;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.DesktopInspectTool;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.server.EvoCodeApi;
import eu.kalafatic.evocode.server.EvoCodeHttpServer;
import eu.kalafatic.evocode.server.StaticContent;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real HTTP surface for desktop tools and read-only WYSIWYG endpoints. */
class DesktopServerApiTest {

    @TempDir
    Path temp;

    private EvoCodeHttpServer server;
    private String baseUrl;
    private HttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private DesktopAutomationUnitTest.InMemoryAttachmentService attachments;
    private DesktopAutomationService desktopService;
    private InMemorySessionService sessionService;
    private String sessionId;

    @BeforeEach
    void setUp() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaces = new InMemoryWorkspaceService(bus);
        var workspace = workspaces.createWorkspace("w",
                eu.kalafatic.evocode.core.model.WorkspaceMode.LOCAL, root.toString());
        sessionService = new InMemorySessionService(bus, workspaces);
        sessionId = sessionService.createSession(new SessionService.CreateSessionRequest(
                "desktop-api", workspace.id(), null, null, null, null)).getId();
        sessionService.transition(sessionId,
                eu.kalafatic.evocode.core.model.SessionState.RUNNING);
        var backend = new DesktopAutomationUnitTest.FakeBackend();
        backend.windowList.add(new WindowInfo("0x77", "API Test Window", "DemoApp",
                "DemoApp,DemoApp", 777, "normal",
                new eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds(5, 6, 640, 480),
                true, false, false, true, 0, 1));
        backend.activeId = "0x77";
        attachments = new DesktopAutomationUnitTest.InMemoryAttachmentService();
        DesktopAutomationConfig config = new DesktopAutomationConfig(true, "auto", false,
                800, 600, 2000, "semantic_then_visual", List.of(), false);
        DesktopEnvironment.Probe probe = DesktopEnvironment.analyze(
                Map.of("DISPLAY", ":0", "XDG_SESSION_TYPE", "x11"),
                new DesktopEnvironment.MachineFacts("Linux", "test", "25", false,
                        Map.of("libX11.so.6", true), Map.of()));
        desktopService = new DesktopAutomationService(config, probe, backend, null,
                () -> attachments, temp);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new DesktopInspectTool(desktopService));
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        var lifecycle = new DefaultEvoCodeLifecycle();
        lifecycle.startAll();
        var configuration = new InMemoryConfigurationService(
                CoreConfiguration.defaults(temp));
        var review = new InMemoryReviewService();
        EvoCodeApi api = new EvoCodeApi(() -> sessionService, () -> workspaces, () -> review,
                new DefaultProviderRegistry(), registry, null, lifecycle, configuration,
                bus, () -> toolEngine, () -> null, () -> null);
        api.setDesktopSupplier(() -> desktopService);
        api.setAttachmentSupplier(() -> attachments);
        int port = PortAllocator.allocate(49520, 80);
        server = new EvoCodeHttpServer("127.0.0.1", port, api,
                new StaticContent.FileSystem(temp));
        server.start(5000, false);
        baseUrl = "http://127.0.0.1:" + port;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
        if (desktopService != null) {
            desktopService.close();
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void desktopStatusScreenshotAndToolExecutionWorkOverHttp() throws Exception {
        HttpResponse<String> caps = get("/api/v1/desktop/capabilities");
        assertEquals(200, caps.statusCode(), caps.body());
        JsonNode capNode = mapper.readTree(caps.body());
        assertEquals("fake", capNode.path("backend").asText());
        assertTrue(capNode.path("desktopAvailable").asBoolean());
        assertFalse(capNode.path("accessibilityAvailable").asBoolean());

        HttpResponse<String> status = get("/api/v1/desktop/status?sessionId=" + sessionId);
        assertEquals(200, status.statusCode(), status.body());
        JsonNode statusNode = mapper.readTree(status.body());
        assertEquals(1, statusNode.path("windows").size());
        assertEquals("0x77", statusNode.path("activeWindow").path("id").asText());
        assertEquals("fake", statusNode.path("capabilities").path("backend").asText());

        HttpResponse<String> shot = get("/api/v1/desktop/screenshot?sessionId=" + sessionId
                + "&maxWidth=400&maxHeight=300");
        assertEquals(200, shot.statusCode(), shot.body());
        JsonNode shotNode = mapper.readTree(shot.body());
        assertEquals("visual_capture", shotNode.path("strategy").asText());
        assertTrue(shotNode.path("width").asInt() <= 400);
        assertTrue(shotNode.path("imageDataUrl").asText().startsWith("data:image/png;base64,"));
        assertFalse(shotNode.path("attachmentId").asText().isBlank());

        // Tool execution through the existing single ToolEngine + /api/v1/tools route.
        HttpResponse<String> tool = post("/api/v1/tools/desktop_inspect/execute",
                "{\"sessionId\":\"" + sessionId + "\",\"action\":\"list_windows\"}");
        assertEquals(200, tool.statusCode(), tool.body());
        JsonNode toolNode = mapper.readTree(tool.body());
        assertEquals("COMPLETED", toolNode.path("toolCall").path("state").asText());
        assertEquals(1, toolNode.path("result").path("output").path("count").asInt(),
                toolNode.toString());

        // Accessibility tree reports a precise 503 error when AT-SPI is disabled.
        HttpResponse<String> tree = get("/api/v1/desktop/tree?sessionId=" + sessionId);
        assertEquals(503, tree.statusCode(), tree.body());
        assertEquals("ACCESSIBILITY_UNAVAILABLE",
                mapper.readTree(tree.body()).path("code").asText());
        for (var attachment : attachments.stored.values()) {
            Files.deleteIfExists(Path.of(attachment.storageRef()));
        }
    }
}
