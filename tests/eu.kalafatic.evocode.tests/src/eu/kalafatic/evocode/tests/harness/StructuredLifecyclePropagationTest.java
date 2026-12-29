package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.ContextComment;
import eu.kalafatic.evocode.core.model.ContextQuote;
import eu.kalafatic.evocode.core.model.Handoff;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.StructuredInput;
import eu.kalafatic.evocode.core.model.StructuredInputAssembler;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.context.StructuredInputJson;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.evolution.EvolutionEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteCandidateService;
import eu.kalafatic.evocode.persistence.service.SqliteHandoffService;
import eu.kalafatic.evocode.persistence.service.SqliteProcessService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Structured context survives the full engineering lifecycle: candidate/evolutionary runs
 * and interrupted-task resume both receive the original quote/comment associations as
 * machine-readable context.
 */
class StructuredLifecyclePropagationTest {

    @TempDir
    Path temp;

    private record Fixture(JGitEngine git, Path repoDir, Workspace workspace,
                           SqliteSessionService sessions, SqliteWorkspaceService workspaces,
                           SqliteDatabaseManager db, DefaultProviderRegistry providers,
                           FakeLlmProvider provider, ToolCallingAgentLoop loop,
                           AgentEngine agentEngine, DefaultModelRouter router,
                           RepositoryOperations ops, InMemoryEventBus bus) {
    }

    private Fixture build(String... responses) throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        Files.createDirectories(repoDir.resolve("src"));
        Files.writeString(repoDir.resolve("src/Greeter.java"), "public class Greeter {}\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("lifecycle.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        Workspace workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);

        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new WriteFileTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);
        ContextEngine contextEngine = new ContextEngine(ops);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        FakeLlmProvider provider = new FakeLlmProvider(responses);
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, contextEngine, sessions);
        return new Fixture(git, repoDir, workspace, sessions, workspaces, db, providers,
                provider, loop, agentEngine, router, ops, bus);
    }

    private StructuredInput structuredInput() {
        return new StructuredInput("Implement a greet() method.",
                List.of(),
                List.of(new ContextQuote("q1", "The Greeter is empty.",
                        "assistant", "m1", 0, 20, "", "", 0)),
                List.of(new ContextComment("c1", "Add the method and verify.",
                        "q1", "m1", "The Greeter is empty.", 0)));
    }

    private void seedStructuredTurn(SqliteSessionService sessions, String sessionId) {
        StructuredInput input = structuredInput();
        sessions.appendMessage(sessionId, MessageRole.USER,
                StructuredInputAssembler.render(input),
                StructuredInputJson.writeString(input));
    }

    private static boolean sawStructure(FakeLlmProvider provider) {
        return provider.requests().stream().anyMatch(request ->
                request.messages().stream().anyMatch(message ->
                        message.content().contains(
                                "Structured user input (machine-readable JSON")
                                && message.content().contains("q1")));
    }

    @Test
    void evolutionaryCandidatesReceiveStructuredContext() throws Exception {
        Fixture f = build(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"implemented greet()\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"greet() present\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}");
        SqliteCandidateService candidates = new SqliteCandidateService(f.db());
        EvolutionEngine evolution = new EvolutionEngine(f.loop(),
                new EvaluationEngine(f.providers(), f.router()), f.agentEngine(), f.bus(),
                () -> candidates, () -> f.sessions(), () -> f.workspaces(), f.git(),
                temp.resolve("isolation"));

        var session = f.sessions().createSession(new SessionService.CreateSessionRequest(
                "evo", f.workspace().id(), null, null, null, null));
        f.sessions().transition(session.getId(), SessionState.RUNNING);
        seedStructuredTurn(f.sessions(), session.getId());

        evolution.evolve(new EvolutionEngine.EvolutionRequest(session.getId(), null,
                "Implement a greet() method.", f.workspace(), f.repoDir(),
                List.of("Minimal modification"), "fake", "fake-model", AgentRole.MAIN, 1));

        assertTrue(sawStructure(f.provider()),
                "candidate agent must receive the machine-readable structured context");
    }

    @Test
    void resumedRunReceivesStructuredContext() throws Exception {
        Fixture f = build(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"Added greet() method.\"}");
        SessionExecutor executor = new SessionExecutor(f.sessions(), f.workspaces(),
                new InMemoryReviewService(), f.providers(), f.router(), f.ops(), null,
                f.agentEngine(), f.loop(), new ChangeManager(f.ops()), f.bus());
        SqliteProcessService processes = new SqliteProcessService(f.db());
        SqliteHandoffService handoffs = new SqliteHandoffService(f.db());
        executor.setProcessSupplier(() -> processes);
        executor.setHandoffSupplier(() -> handoffs);

        var session = f.sessions().createSession(new SessionService.CreateSessionRequest(
                "resume", f.workspace().id(), null, null, null, null));
        String sessionId = session.getId();
        seedStructuredTurn(f.sessions(), sessionId);
        f.sessions().transition(sessionId, SessionState.RUNNING);
        f.sessions().transition(sessionId, SessionState.SUSPENDED);
        handoffs.record(new Handoff(UUID.randomUUID().toString(), sessionId, null, null,
                "Implement a greet() method.", null, "Structured turn recorded.",
                "Implement greet() and verify.", null, "src/Greeter.java", null, null,
                "add greet()", Instant.now()));

        executor.resume(sessionId);
        for (int i = 0; i < 200; i++) {
            SessionState state = f.sessions().getSession(sessionId).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                break;
            }
            Thread.sleep(50);
        }

        assertTrue(sawStructure(f.provider()),
                "resumed agent must receive the machine-readable structured context");
        assertEquals(SessionState.WAITING_FOR_APPROVAL, f.sessions().getSession(sessionId)
                .orElseThrow().getState());
    }
}
