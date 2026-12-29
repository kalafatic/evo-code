package eu.kalafatic.evocode.tests.desktop;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.AttachmentService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Screenshot/image delivery through the existing ChatMessage.images infrastructure:
 * vision-capable models receive the image data URL; non-vision models receive an
 * explicit limitation instead of a silently dropped attachment.
 */
class DesktopVisionDeliveryTest {

    @TempDir
    Path temp;

    private static final class ScriptProvider implements LlmProvider {
        private final String id;
        private final String modelId;
        private final Set<String> capabilities;
        private final Deque<String> script = new ArrayDeque<>();
        final List<ChatRequest> requests = new ArrayList<>();

        ScriptProvider(String id, String modelId, Set<String> capabilities,
                       String... responses) {
            this.id = id;
            this.modelId = modelId;
            this.capabilities = capabilities;
            for (String response : responses) {
                script.addLast(response);
            }
        }

        @Override public String providerId() { return id; }
        @Override public String displayName() { return "Scripted " + id; }
        @Override public String baseUrl() { return "fake://" + id; }
        @Override public boolean isLocal() { return true; }

        @Override public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition(modelId, modelId, id, 32768, true, 0, "",
                    false, capabilities));
        }

        @Override public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }

        @Override public ChatResponse complete(ChatRequest request) {
            requests.add(request);
            String response = script.size() > 1 ? script.removeFirst() : script.peekFirst();
            if (response == null) {
                response = "{\"final\":\"done\"}";
            }
            return new ChatResponse(response, "stop", 10, 5);
        }
    }

    private static final class ScreenshotStubTool implements Tool {
        final AtomicInteger calls = new AtomicInteger();
        private final String attachmentId;

        ScreenshotStubTool(String attachmentId) {
            this.attachmentId = attachmentId;
        }

        @Override public ToolDefinition definition() {
            return new ToolDefinition("screenshot_stub",
                    "stub returning a screenshot attachment id",
                    "{\"type\":\"object\",\"properties\":{}}", true, ToolScope.SYSTEM);
        }

        @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            calls.incrementAndGet();
            return ToolResult.ok("{\"attachmentId\":\"" + attachmentId + "\"}",
                    List.of(attachmentId));
        }
    }

    private Path screenshotFile() throws Exception {
        BufferedImage image = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.GREEN);
        g.fillRect(0, 0, 64, 48);
        g.dispose();
        Path file = temp.resolve("shot.png");
        ImageIO.write(image, "png", file.toFile());
        return file;
    }

    private AttachmentService attachmentService(Path file, String sessionId) {
        return new AttachmentService() {
            @Override public ContentAttachment store(String sid, String filename, String mime,
                                                     byte[] content) {
                throw new UnsupportedOperationException();
            }
            @Override public Optional<ContentAttachment> find(String id) {
                if (!"att-1".equals(id)) {
                    return Optional.empty();
                }
                try {
                    return Optional.of(new ContentAttachment("att-1", sessionId,
                            "desktop-screenshot.png", "image/png",
                            Files.size(file), "sha", file.toString(),
                            ContentAttachment.BINARY_AVAILABLE, null, "", Instant.now()));
                } catch (Exception e) {
                    return Optional.empty();
                }
            }
            @Override public List<ContentAttachment> listBySession(String sid) {
                return find("att-1").map(List::of).orElse(List.of());
            }
            @Override public void delete(String id) {
            }
        };
    }

    private record LoopSetup(ToolCallingAgentLoop loop, DefaultToolRegistry registry,
                             DefaultProviderRegistry providers, ScreenshotStubTool tool,
                             Workspace workspace, Session session,
                             InMemorySessionService sessions) {
    }

    private LoopSetup setup() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# test\n");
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
        DefaultToolRegistry registry = new DefaultToolRegistry();
        ScreenshotStubTool stub = new ScreenshotStubTool("att-1");
        registry.register(stub);
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        InMemorySessionService sessions = new InMemorySessionService(bus, workspaces);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine, registry,
                new ContextEngine(ops), sessions);
        var created = sessions.createSession(
                new eu.kalafatic.evocode.core.service.SessionService.CreateSessionRequest(
                        "vision", workspace.id(), null, null, null, null));
        sessions.transition(created.getId(), SessionState.RUNNING);
        Session session = sessions.getSession(created.getId()).orElseThrow();
        return new LoopSetup(loop, registry, providers, stub, workspace, session, sessions);
    }

    @Test
    void visionModelReceivesScreenshotImageDataUrl() throws Exception {
        LoopSetup s = setup();
        ScriptProvider vision = new ScriptProvider("fake", "vision-model",
                Set.of("completion", "tools", "vision"),
                "{\"tool\":\"screenshot_stub\",\"arguments\":{}}",
                "{\"final\":\"captured\"}");
        s.providers().register(vision);
        AttachmentService attachments = attachmentService(screenshotFile(), s.session().getId());
        var outcome = s.loop().run(s.workspace(), s.session(), "capture screenshot", "fake",
                "vision-model", Map.of("attachmentService", attachments), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertEquals(1, s.tool().calls.get());
        assertTrue(vision.requests.size() >= 2);
        boolean imageSeen = vision.requests.stream()
                .flatMap(r -> r.messages().stream())
                .anyMatch(m -> !m.images().isEmpty()
                        && m.images().get(0).startsWith("data:image/png;base64,"));
        assertTrue(imageSeen, "vision-capable model must receive the screenshot image");
        boolean limitationSeen = vision.requests.stream()
                .flatMap(r -> r.messages().stream())
                .anyMatch(m -> m.content().contains("does not declare image/vision input"));
        assertFalse(limitationSeen);
    }

    @Test
    void nonVisionModelGetsExplicitLimitationAndNoImageBytes() throws Exception {
        LoopSetup s = setup();
        ScriptProvider textOnly = new ScriptProvider("fake", "text-model",
                Set.of("completion", "tools"),
                "{\"tool\":\"screenshot_stub\",\"arguments\":{}}",
                "{\"final\":\"done\"}");
        s.providers().register(textOnly);
        AttachmentService attachments = attachmentService(screenshotFile(), s.session().getId());
        var outcome = s.loop().run(s.workspace(), s.session(), "capture screenshot", "fake",
                "text-model", Map.of("attachmentService", attachments), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        boolean imageSeen = textOnly.requests.stream()
                .flatMap(r -> r.messages().stream())
                .anyMatch(m -> !m.images().isEmpty());
        assertFalse(imageSeen, "non-vision model must not be sent image data URLs");
        boolean limitationSeen = textOnly.requests.stream()
                .flatMap(r -> r.messages().stream())
                .anyMatch(m -> m.content().contains("does not declare image/vision input"));
        assertTrue(limitationSeen, "non-vision limitation must be reported in the conversation");
    }
}
