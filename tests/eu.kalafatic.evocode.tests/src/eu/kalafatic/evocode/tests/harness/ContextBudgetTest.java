package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Token-aware context budgeting and usage telemetry regressions. */
class ContextBudgetTest {

    @TempDir
    Path temp;

    @Test
    void estimateAndTruncateKeepHeadAndTailWithMarker() {
        String text = "HEAD-" + "x".repeat(8000) + "-TAIL";
        int tokens = ContextEngine.estimateTokens(text);
        assertTrue(tokens > 100);
        String truncated = new ContextEngine(null).truncateToTokens(text, 80);
        assertTrue(truncated.startsWith("HEAD-"), truncated.substring(0, 40));
        assertTrue(truncated.endsWith("-TAIL"), truncated.substring(
                Math.max(0, truncated.length() - 40)));
        assertTrue(truncated.contains("truncated"), truncated);
        assertTrue(ContextEngine.estimateTokens(truncated) <= 80,
                "truncated tokens=" + ContextEngine.estimateTokens(truncated));
    }

    @Test
    void fitToBudgetPreservesPrimarySystemAndTaskAndNewestMessages() {
        ContextEngine engine = new ContextEngine(null);
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system("SYSTEM " + "s".repeat(4000)));
        messages.add(ChatMessage.user("Task: implement feature"));
        messages.add(ChatMessage.assistant("{\"tool\":\"old\"}"));
        messages.add(ChatMessage.user("Tool result (old): " + "o".repeat(4000)));
        messages.add(ChatMessage.user("Tool result (new): " + "n".repeat(4000)));
        var fit = engine.fitToBudget(messages, 300);
        assertTrue(fit.estimatedTokens() <= 300,
                "estimated=" + fit.estimatedTokens());
        assertEquals(MessageRole.SYSTEM, fit.messages().get(0).role());
        assertTrue(fit.messages().stream().anyMatch(m ->
                m.role() == MessageRole.USER && m.content().startsWith("Task:")));
        assertTrue(fit.messages().stream().anyMatch(m ->
                m.content().contains("Tool result (new):")));
        assertFalse(fit.messages().stream().anyMatch(m ->
                m.content().contains("Tool result (old):")),
                "oldest expendable message should be dropped first");
        assertTrue(fit.truncatedMessages() > 0 || fit.droppedMessages() > 0);
    }

    @Test
    void systemPromptAndTaskAloneAreTruncatedToBudget() {
        ContextEngine engine = new ContextEngine(null);
        List<ChatMessage> messages = List.of(
                ChatMessage.system("S".repeat(10000)),
                ChatMessage.user("Task: " + "T".repeat(10000)));
        var fit = engine.fitToBudget(messages, 256);
        assertTrue(fit.estimatedTokens() <= 256, "estimated=" + fit.estimatedTokens());
        assertEquals(2, fit.messages().size());
        assertTrue(fit.truncatedMessages() >= 2);
    }

    @Test
    void loopAppliesBudgetTruncatesToolOutputAndPublishesUsageEvent() throws Exception {
        Path root = temp.resolve("workspace");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine gitEngine = new JGitEngine();
        gitEngine.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        gitEngine.commit(repoDir, "seed", "T", "t@example.org");

        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaceService = new InMemoryWorkspaceService(bus);
        Workspace workspace = workspaceService.createWorkspace("budget", WorkspaceMode.LOCAL,
                root.toString());
        workspaceService.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryWorkspaceManager workspaceManager = new RepositoryWorkspaceManager(gitEngine);
        RepositoryOperations operations = new RepositoryOperations(gitEngine,
                workspaceManager::repositoryDir);
        DefaultToolRegistry toolRegistry = new DefaultToolRegistry();
        toolRegistry.register(new BigOutputTool());
        ToolEngine toolEngine = new ToolEngine(toolRegistry, bus);
        InMemorySessionService sessionService = new InMemorySessionService(bus, workspaceService);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        FakeLlmProvider provider = new FakeLlmProvider(
                "{\"tool\":\"big_output\",\"arguments\":{}}", "{\"final\":\"done\"}") {
            @Override
            public Map<String, String> getConfiguration() {
                return Map.of("reasoning", "disabled");
            }
        };
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");
        AgentEngine agentEngine = new AgentEngine(bus);
        ContextEngine contextEngine = new ContextEngine(operations);
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                toolRegistry, contextEngine, sessionService);
        SessionExecutor executor = new SessionExecutor(sessionService, workspaceService,
                new InMemoryReviewService(), providers, router, operations, null, agentEngine,
                loop, new ChangeManager(operations), bus);

        List<String> usageEvents = new CopyOnWriteArrayList<>();
        bus.subscribe(e -> e.type() == EvoCodeEventType.MODEL_USAGE_RECORDED,
                e -> usageEvents.add(e.dataJson()));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "context-budget", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "inspect large output");
        long deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline) {
            if (sessionService.getSession(session.getId()).orElseThrow().getState().isTerminal()) {
                break;
            }
            Thread.sleep(40);
        }
        assertEquals(SessionState.COMPLETED,
                sessionService.getSession(session.getId()).orElseThrow().getState());
        assertFalse(usageEvents.isEmpty(), "MODEL_USAGE_RECORDED events expected");
        String firstUsage = usageEvents.get(0);
        assertTrue(firstUsage.contains("\"contextWindowTokens\":4096"), firstUsage);
        assertTrue(firstUsage.contains("\"maxPromptTokens\":"), firstUsage);
        assertTrue(firstUsage.contains("\"reasoningSetting\":\"disabled\""), firstUsage);

        // Every request must fit within the prompt budget and the huge tool output must
        // be truncated in the model-facing message (the persisted tool call keeps it).
        for (var request : provider.requests()) {
            assertTrue(request.maxTokens() == 1024,
                    "request maxTokens should be budgeted, was " + request.maxTokens());
            int estimated = request.messages().stream()
                    .mapToInt(ContextEngine::estimateTokens).sum();
            assertTrue(estimated <= 2816, "estimated prompt tokens=" + estimated);
        }
        boolean sawTruncatedToolResult = provider.requests().stream()
                .flatMap(r -> r.messages().stream())
                .filter(m -> m.content().contains("Tool result (big_output)"))
                .anyMatch(m -> m.content().contains("truncated")
                        && m.content().length() < 5000);
        assertTrue(sawTruncatedToolResult,
                "large tool output must be truncated for the model");
    }

    static final class BigOutputTool implements Tool {
        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("big_output", "Return a large diagnostic output.",
                    "{\"type\":\"object\",\"properties\":{}}", true, ToolScope.SYSTEM);
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            return ToolResult.ok("BEGIN-" + "Z".repeat(20000) + "-END");
        }
    }
}
