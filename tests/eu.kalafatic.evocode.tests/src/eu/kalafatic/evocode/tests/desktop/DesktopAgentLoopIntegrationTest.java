package eu.kalafatic.evocode.tests.desktop;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationConfig;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationService;
import eu.kalafatic.evocode.harness.desktop.DesktopEnvironment;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.DesktopCommitTool;
import eu.kalafatic.evocode.harness.tools.DesktopInspectTool;
import eu.kalafatic.evocode.harness.tools.DesktopInteractTool;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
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
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 4 agent-loop integration: desktop tools execute through the existing
 * ToolEngine/ToolCallingAgentLoop (no second runtime), with explicit observation,
 * failure recovery and honest strategy/verification reporting.
 */
class DesktopAgentLoopIntegrationTest {

    @TempDir
    Path temp;

    private static final class ScriptProvider implements LlmProvider {
        private final Deque<String> script = new ArrayDeque<>();
        final List<ChatRequest> requests = new ArrayList<>();

        ScriptProvider(String... responses) {
            for (String response : responses) {
                script.addLast(response);
            }
        }

        @Override public String providerId() { return "fake"; }
        @Override public String displayName() { return "Scripted"; }
        @Override public String baseUrl() { return "fake://scripted"; }
        @Override public boolean isLocal() { return true; }
        @Override public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("fake-model", "Fake", "fake", 32768, true));
        }
        @Override public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }
        @Override public ChatResponse complete(ChatRequest request) {
            requests.add(request);
            String next = script.size() > 1 ? script.removeFirst() : script.peekFirst();
            return new ChatResponse(next == null ? "{\"final\":\"done\"}" : next,
                    "stop", 10, 5);
        }
    }

    private record Setup(ToolCallingAgentLoop loop, DefaultToolRegistry registry,
                         DefaultProviderRegistry providers,
                         DesktopAutomationUnitTest.FakeBackend backend,
                         DesktopAutomationService service,
                         Workspace workspace, InMemorySessionService sessions,
                         String sessionId) {
    }

    private Setup setup(ScriptProvider provider) throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# t\n");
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
        DesktopAutomationUnitTest.FakeBackend backend =
                new DesktopAutomationUnitTest.FakeBackend();
        backend.windowList.add(new WindowInfo("0x100", "Demo Window", "DemoApp",
                "DemoApp,DemoApp", 4242, "normal",
                new eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds(10, 10, 600, 400),
                true, false, false, true, 0, 100));
        backend.activeId = "0x100";
        DesktopAutomationConfig config = new DesktopAutomationConfig(true, "auto", false,
                800, 600, 2000, "semantic_then_visual", List.of(), false);
        DesktopEnvironment.Probe probe = DesktopEnvironment.analyze(
                Map.of("DISPLAY", ":0", "XDG_SESSION_TYPE", "x11"),
                new DesktopEnvironment.MachineFacts("Linux", "test", "25", false,
                        Map.of("libX11.so.6", true), Map.of()));
        DesktopAutomationService service = new DesktopAutomationService(config, probe,
                backend, null, null, temp);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new DesktopInspectTool(service));
        registry.register(new DesktopInteractTool(service));
        registry.register(new DesktopCommitTool(service));
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        InMemorySessionService sessions = new InMemorySessionService(bus, workspaces);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine, registry,
                new ContextEngine(ops), sessions);
        var created = sessions.createSession(
                new SessionService.CreateSessionRequest("desktop", workspace.id(),
                        "fake", "fake-model", null, null));
        sessions.transition(created.getId(), SessionState.RUNNING);
        return new Setup(loop, registry, providers, backend, service, workspace, sessions,
                created.getId());
    }

    @Test
    void agentObservesInteractsAndReportsStrategyHonestly() throws Exception {
        ScriptProvider provider = new ScriptProvider(
                "{\"tool\":\"desktop_inspect\",\"arguments\":{\"action\":\"list_windows\"}}",
                "{\"tool\":\"desktop_interact\",\"arguments\":{\"action\":\"click\","
                        + "\"x\":50,\"y\":60}}",
                "{\"tool\":\"desktop_inspect\",\"arguments\":{\"action\":\"get_active_window\"}}",
                "{\"final\":\"clicked at 50,60; observed active window Demo Window\"}");
        Setup s = setup(provider);
        try {
            var session = s.sessions().getSession(s.sessionId()).orElseThrow();
            var outcome = s.loop().run(s.workspace(), session,
                    "inspect windows, click 50,60 and observe", "fake", "fake-model",
                    Map.of(), () -> false);
            assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
            assertFalse(outcome.mutatingToolFailed());
            assertEquals(3, outcome.toolCalls());
            assertTrue(s.backend().calls.contains("windows"));
            assertTrue(s.backend().calls.stream().anyMatch(c -> c.startsWith("click:50,60")));
            // The model request history contains explicit tool observations and strategy.
            String allMessages = provider.requests.stream()
                    .flatMap(r -> r.messages().stream())
                    .map(m -> m.content() == null ? "" : m.content())
                    .reduce("", (a, b) -> a + "\n" + b);
            assertTrue(allMessages.contains("Demo Window"), allMessages);
            assertTrue(allMessages.contains("visual_coordinate"), allMessages);
            assertTrue(allMessages.contains("unverified"), allMessages);
        } finally {
            s.service().close();
        }
    }

    @Test
    void failedCoordinateInteractionIsObservedAndNeverCertifiedAsCleanSuccess() throws Exception {
        ScriptProvider provider = new ScriptProvider(
                "{\"tool\":\"desktop_interact\",\"arguments\":{\"action\":\"click\","
                        + "\"x\":50000,\"y\":50000}}",
                "{\"tool\":\"desktop_inspect\",\"arguments\":{\"action\":\"list_windows\"}}",
                "{\"final\":\"the click failed with invalid coordinates; windows re-inspected\"}");
        Setup s = setup(provider);
        try {
            var session = s.sessions().getSession(s.sessionId()).orElseThrow();
            var outcome = s.loop().run(s.workspace(), session,
                    "click invalid coordinates then recover", "fake", "fake-model",
                    Map.of(), () -> false);
            // The loop can continue after an error, but the mutating failure must be
            // recorded so SessionExecutor never certifies completion from the final text.
            assertTrue(outcome.mutatingToolFailed(),
                    "failed coordinate interaction must mark mutatingToolFailed");
            String allMessages = provider.requests.stream()
                    .flatMap(r -> r.messages().stream())
                    .map(m -> m.content() == null ? "" : m.content())
                    .reduce("", (a, b) -> a + "\n" + b);
            assertTrue(allMessages.contains("INVALID_COORDINATES")
                            || allMessages.contains("outside virtual desktop"),
                    allMessages);
            assertTrue(allMessages.contains("Demo Window"),
                    "agent must re-observe state after failure");
        } finally {
            s.service().close();
        }
    }

    @Test
    void blockedDesktopCommitRespectsExistingApprovalPolicy() throws Exception {
        ScriptProvider provider = new ScriptProvider(
                "{\"tool\":\"desktop_commit\",\"arguments\":{\"action\":\"click\","
                        + "\"x\":50,\"y\":60,\"confirm\":true,\"risk\":\"persistent\"}}",
                "{\"tool\":\"desktop_inspect\",\"arguments\":{\"action\":\"list_windows\"}}",
                "{\"final\":\"desktop_commit was blocked by the approval policy; I only "
                        + "inspected windows and did not click\"}");
        Setup s = setup(provider);
        try {
            var session = s.sessions().getSession(s.sessionId()).orElseThrow();
            var outcome = s.loop().run(s.workspace(), session, "attempt persistent click",
                    "fake", "fake-model", Map.of("blockedTools", Set.of("desktop_commit")),
                    () -> false);
            assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
            assertFalse(s.backend().calls.stream().anyMatch(c -> c.startsWith("click:")),
                    "blocked desktop_commit must never reach backend: " + s.backend().calls);
            String messages = provider.requests.stream()
                    .flatMap(r -> r.messages().stream())
                    .map(m -> m.content() == null ? "" : m.content())
                    .reduce("", (a, b) -> a + "\n" + b);
            assertTrue(messages.contains("blocked by the approval policy"), messages);
            assertTrue(messages.contains("Request explicit user approval"), messages);
            assertTrue(s.backend().calls.contains("windows"),
                    "read-only inspection remains available under the approval policy");
        } finally {
            s.service().close();
        }
    }

}
