package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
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
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * W6 — evaluator feedback and rework: a rejected implementation must receive the
 * evaluator's findings in the SAME session (never a new session), the agent must be able
 * to use tools during rework, the evaluator must run again, and the full rework history
 * must be recorded and visible.
 */
class FeedbackReworkTest {

    @TempDir
    Path temp;

    private Path repoDir;
    private Workspace workspace;
    private InMemorySessionService sessionService;
    private SessionExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        Path root = temp.resolve("workspace");
        Files.createDirectories(root);
        repoDir = root.resolve("project");
        JGitEngine gitEngine = new JGitEngine();
        gitEngine.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        gitEngine.commit(repoDir, "seed", "Test", "t@example.org");

        RepositoryWorkspaceManager workspaceManager = new RepositoryWorkspaceManager(gitEngine);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaceService = new InMemoryWorkspaceService(bus);
        workspace = workspaceService.createWorkspace("feedback", WorkspaceMode.LOCAL,
                root.toString());
        workspaceService.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryOperations operations = new RepositoryOperations(gitEngine,
                workspaceManager::repositoryDir);
        sessionService = new InMemorySessionService(bus, workspaceService);

        DefaultToolRegistry toolRegistry = new DefaultToolRegistry();
        toolRegistry.register(new WriteFileTool());
        ToolEngine toolEngine = new ToolEngine(toolRegistry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);
        ContextEngine contextEngine = new ContextEngine(operations);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new FakeLlmProvider(
                // MAIN: incomplete implementation.
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/X.java\","
                        + "\"content\":\"public class X { }\"}}",
                "{\"final\":\"Created X\"}",
                // EVALUATOR: reject with actionable findings.
                "{\"verdict\":\"NEEDS_REWORK\",\"findings\":\"apostrophes are treated as "
                        + "word separators\",\"confidence\":\"high\","
                        + "\"recommendedAction\":\"include apostrophes in the word boundary\"}",
                // MAIN rework: fixes it via a tool.
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/X.java\","
                        + "\"content\":\"public class X { public int f() { return 1; } }\"}}",
                "{\"final\":\"fixed\"}",
                // EVALUATOR: accept.
                "{\"verdict\":\"PASS\",\"findings\":\"correct\",\"confidence\":\"high\","
                        + "\"recommendedAction\":\"none\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                toolRegistry, contextEngine, sessionService);
        ChangeManager changeManager = new ChangeManager(operations);
        executor = new SessionExecutor(sessionService, workspaceService,
                new InMemoryReviewService(), providers, router, operations, null,
                agentEngine, loop, changeManager, bus);
        executor.setEvaluationEngine(new EvaluationEngine(providers, router));
        executor.setMaxReworkCycles(2);
    }

    @Test
    void rejectedImplementationIsReworkedInSameSessionWithFeedbackVisible() throws Exception {
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "feedback", workspace.id(), null, null, null, null));
        executor.submit(session.getId(), "Fix the word counter.");

        assertEquals(SessionState.WAITING_FOR_APPROVAL, awaitTerminal(session.getId()));

        // Rework happened: the final file contains the fixed implementation.
        String content = Files.readString(repoDir.resolve("src/X.java"));
        assertTrue(content.contains("f()"), content);

        // The evaluator findings were delivered as a rework message in the SAME session
        // (never a new session), and are visible to the model in the rework request.
        var messages = sessionService.listMessages(session.getId());
        boolean feedbackRecorded = messages.stream()
                .anyMatch(m -> m.content() != null
                        && m.content().contains("apostrophes are treated as word separators"));
        assertTrue(feedbackRecorded, "evaluator findings must be recorded in the session");

        boolean reworkMarker = messages.stream()
                .anyMatch(m -> m.content() != null && m.content().startsWith("[Rework 1]"));
        assertTrue(reworkMarker, "rework turn must be marked in the session history");
    }

    private SessionState awaitTerminal(String sessionId) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            SessionState state = sessionService.getSession(sessionId).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                return state;
            }
            Thread.sleep(50);
        }
        return sessionService.getSession(sessionId).orElseThrow().getState();
    }
}
