package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.OllamaProvider;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.MessageRole;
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
import eu.kalafatic.evocode.harness.tools.ListFilesTool;
import eu.kalafatic.evocode.harness.tools.ReadFileTool;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REAL-MODEL end-to-end test (distinct from the deterministic {@link FakeLlmProvider}
 * tests): a complete engineering task is run through the native harness against a real
 * local model (Ollama {@code llama3.2:3b} when available). Skipped automatically when no
 * usable local model is reachable.
 */
class RealModelEndToEndTest {

    @TempDir
    Path temp;

    private static boolean ollamaReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", 11434), 1500);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void completesATaskAgainstARealLocalModel() throws Exception {
        Assumptions.assumeTrue(ollamaReachable(), "Ollama not reachable; real-model test skipped");
        OllamaProvider provider = OllamaProvider.localDefault();
        List<ModelDefinition> models = provider.listModels();
        ModelDefinition model = models.stream()
                .filter(m -> "llama3.2:3b".equals(m.id()))
                .findFirst()
                .orElseGet(() -> models.stream()
                        .filter(ModelDefinition::available)
                        .filter(m -> m.contextWindowTokens() >= 4096)
                        .findFirst().orElse(null));
        Assumptions.assumeTrue(model != null, "no usable local coding model; real-model test skipped");
        // Pre-probe: the TCP port may be open while the model is still loading or stuck.
        // Skip (reporting the limitation) rather than fail when the external model does
        // not respond within a bounded time.
        Assumptions.assumeTrue(modelResponds(model.id()),
                "local model '" + model.id() + "' did not respond within 20s; "
                        + "skipping real-model test (external model unavailable or too slow)");

        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaces = new InMemoryWorkspaceService(bus);
        Workspace workspace = workspaces.createWorkspace("real", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);
        InMemorySessionService sessions = new InMemorySessionService(bus, workspaces);

        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new ListFilesTool());
        registry.register(new ReadFileTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("ollama", model.id());

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessions, 8);
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine, loop,
                new ChangeManager(ops), bus);

        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "real", workspace.id(), null, null, null, null));
        executor.submit(session.getId(), "Reply with the single word: ok");

        SessionState state = awaitTerminal(sessions, session.getId(), 120_000);
        assertTrue(state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL,
                "real-model task must reach a terminal or approval state, was " + state);

        String assistant = sessions.listMessages(session.getId()).stream()
                .filter(m -> m.role() == MessageRole.ASSISTANT)
                .map(m -> m.content())
                .filter(c -> c != null && !c.isBlank())
                .findFirst().orElse("");
        assertFalse(assistant.isBlank(), "the real model must produce a non-empty answer");
    }

    /** Bounded probe: true when the local model answers a trivial prompt within 20s. */
    private static boolean modelResponds(String modelId) {
        try {
            OllamaProvider probe = new OllamaProvider("ollama-probe", "Ollama probe",
                    OllamaProvider.DEFAULT_BASE_URL, java.time.Duration.ofSeconds(20));
            var response = probe.complete(new ChatRequest(modelId,
                    java.util.List.of(ChatMessage.user("Say ok")), 0.0, 4));
            return response.content() != null && !response.content().isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    private static SessionState awaitTerminal(InMemorySessionService sessions, String id,
                                              long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            SessionState state = sessions.getSession(id).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                return state;
            }
            Thread.sleep(250);
        }
        return sessions.getSession(id).orElseThrow().getState();
    }
}
