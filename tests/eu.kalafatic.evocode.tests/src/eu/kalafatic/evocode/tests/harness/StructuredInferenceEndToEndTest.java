package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.core.model.ContextComment;
import eu.kalafatic.evocode.core.model.ContextQuote;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.StructuredInput;
import eu.kalafatic.evocode.core.model.StructuredInputAssembler;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.ReviewService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.context.StructuredInputJson;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.ListFilesTool;
import eu.kalafatic.evocode.harness.tools.ReadFileTool;
import eu.kalafatic.evocode.harness.tools.DelegateTaskTool;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end proof that a structured user turn (prompt + quotes + multiple anchored
 * comments + attachment content) reaches the actual model-facing request with its
 * associations intact, and that the structure is persisted with the conversation.
 */
class StructuredInferenceEndToEndTest {

    @TempDir
    Path temp;

    private SessionExecutor executor;
    private InMemorySessionService sessionService;
    private Workspace workspace;
    private FakeLlmProvider provider;
    private DefaultProviderRegistry providers;

    @BeforeEach
    void setUp() throws Exception {
        Path root = temp.resolve("workspace");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine gitEngine = new JGitEngine();
        gitEngine.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        gitEngine.commit(repoDir, "seed", "Test", "t@example.org");

        RepositoryWorkspaceManager workspaceManager = new RepositoryWorkspaceManager(gitEngine);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaceService = new InMemoryWorkspaceService(bus);
        workspace = workspaceService.createWorkspace("structured", WorkspaceMode.LOCAL,
                root.toString());
        workspaceService.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));

        RepositoryOperations operations = new RepositoryOperations(gitEngine,
                workspaceManager::repositoryDir);
        DefaultToolRegistry toolRegistry = new DefaultToolRegistry();
        toolRegistry.register(new ListFilesTool());
        toolRegistry.register(new ReadFileTool());
        ToolEngine toolEngine = new ToolEngine(toolRegistry, bus);
        sessionService = new InMemorySessionService(bus, workspaceService);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        this.providers = providers;
        provider = new FakeLlmProvider("{\"final\":\"Structured input received.\"}");
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        AgentEngine agentEngine = new AgentEngine(bus);
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                toolRegistry, new ContextEngine(operations), sessionService);
        toolRegistry.register(new DelegateTaskTool(providers, router, loop, agentEngine,
                bus, () -> sessionService));
        ReviewService reviews = new InMemoryReviewService();
        executor = new SessionExecutor(sessionService, workspaceService, reviews, providers,
                router, operations, null, agentEngine, loop,
                new ChangeManager(operations), bus);
    }

    @Test
    void structuredTurnReachesProviderAndPersistsAssociations() throws Exception {
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "structured", workspace.id(), "fake", "fake-model", null, null));

        ContentAttachment attachment = new ContentAttachment("att-1", session.getId(),
                "Greeter.java", "text/x-java", 42, "sha256:abc", "path",
                ContentAttachment.AVAILABLE,
                "public class Greeter { String greet() { return \"Hi\"; } }", "",
                Instant.now());
        ContextQuote quote = new ContextQuote("q-1", "The assumption is invalid.",
                "assistant", "msg-7", 12, 38, "before", "after", 0);
        ContextComment first = new ContextComment("c-1", "This statement is incorrect.",
                "q-1", "msg-7", "The assumption is invalid.", 0);
        ContextComment second = new ContextComment("c-2",
                "Compare this with the previous implementation.", "", "msg-3",
                "previous implementation", 1);
        StructuredInput input = new StructuredInput("Review the attached implementation.",
                List.of(attachment), List.of(quote), List.of(first, second));

        executor.submit(session.getId(), input, null, null);
        var finalSession = awaitTerminal(session.getId());
        assertEquals(SessionState.COMPLETED, finalSession.getState());

        assertFalse(provider.requests().isEmpty(), "the provider must be called");
        String modelFacing = provider.requests().get(0).messages().stream()
                .map(message -> message.content())
                .reduce("", (a, b) -> a + "\n" + b);

        assertTrue(modelFacing.contains("USER REQUEST:"));
        assertTrue(modelFacing.contains("Review the attached implementation."));
        assertTrue(modelFacing.contains("QUOTED CONTEXT (1):"));
        assertTrue(modelFacing.contains("Quote ID: q-1"));
        assertTrue(modelFacing.contains("The assumption is invalid."));
        assertTrue(modelFacing.contains("USER COMMENTS (2):"));
        assertTrue(modelFacing.contains("Comment ID: c-1 (on quote q-1)"));
        assertTrue(modelFacing.contains("This statement is incorrect."));
        assertTrue(modelFacing.contains("Comment ID: c-2"));
        assertTrue(modelFacing.contains("Compare this with the previous implementation."));
        assertTrue(modelFacing.contains("ATTACHMENTS (1):"));
        assertTrue(modelFacing.contains("Greeter.java"));
        assertTrue(modelFacing.contains("public class Greeter"));
        // The machine-readable structure is also available to agents/tools.
        assertTrue(modelFacing.contains("Structured user input (machine-readable JSON"));

        var messages = sessionService.listMessages(session.getId());
        var user = messages.stream().filter(message -> message.role() == MessageRole.USER)
                .findFirst().orElseThrow();
        assertTrue(user.hasMetadata(), "structured metadata must be persisted");
        assertEquals(StructuredInputAssembler.render(input), user.content(),
                "persisted content is exactly the model-facing representation");
        StructuredInput persisted = StructuredInputJson.parseMetadata(user.metadataJson());
        assertEquals("q-1", persisted.quotes().get(0).id());
        assertEquals(2, persisted.comments().size());
        assertEquals("q-1", persisted.comments().get(0).quoteId());
        assertEquals("att-1", persisted.attachments().get(0).id());
    }

    @Test
    void plainTextSubmissionRemainsBackwardCompatible() throws Exception {
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "plain", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "Create nothing, just answer.");

        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        var user = sessionService.listMessages(session.getId()).stream()
                .filter(message -> message.role() == MessageRole.USER)
                .findFirst().orElseThrow();
        assertEquals("Create nothing, just answer.", user.content());
        assertFalse(user.hasMetadata());
        assertTrue(provider.requests().get(0).messages().stream()
                .anyMatch(message -> message.content().contains("Create nothing")));
    }

    @Test
    void delegatedAgentsReceiveStructuredContext() throws Exception {
        FakeLlmProvider delegating = FakeLlmProvider.withId("delegating",
                "{\"tool\":\"delegate_task\",\"arguments\":{\"task\":\"summarize\","
                        + "\"role\":\"ANALYZER\",\"providerId\":\"delegating\","
                        + "\"modelId\":\"fake-model\"}}",
                "{\"tool\":\"list_files\",\"arguments\":{}}",
                "{\"final\":\"specialist result\"}",
                "{\"final\":\"coordinator done\"}");
        providers.register(delegating);
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "delegated", workspace.id(), "delegating", "fake-model", null, null));
        StructuredInput input = new StructuredInput("Review the design", List.of(),
                List.of(new ContextQuote("q-1", "quoted evidence", "assistant",
                        "msg-1", 0, 15, "", "", 0)),
                List.of(new ContextComment("c-1", "explain", "q-1", "msg-1",
                        "quoted evidence", 0)));

        executor.submit(session.getId(), input, null, null);
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());

        long withStructuredContext = delegating.requests().stream()
                .filter(request -> request.messages().stream()
                        .anyMatch(message -> message.content()
                                .contains("Structured user input (machine-readable JSON")
                                && message.content().contains("q-1")))
                .count();
        assertTrue(withStructuredContext >= 2,
                "coordinator and delegated specialist must both receive the structure, got "
                        + withStructuredContext + " of " + delegating.requests().size());
    }

    private eu.kalafatic.evocode.core.model.Session awaitTerminal(String sessionId)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            var session = sessionService.getSession(sessionId).orElseThrow();
            if (session.getState().isTerminal()
                    || session.getState() == SessionState.WAITING_FOR_APPROVAL) {
                return session;
            }
            Thread.sleep(40);
        }
        return sessionService.getSession(sessionId).orElseThrow();
    }
}
