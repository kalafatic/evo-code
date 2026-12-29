package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.evolution.EvolutionEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteCandidateService;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Genuine evolutionary execution: candidates are isolated, independently evaluated and
 * selected; the winner is safely integrated into the baseline (and integration is refused
 * when the baseline changed since the candidate branched).
 */
class EvolutionEngineTest {

    @TempDir
    Path temp;

    private record Harness(JGitEngine git, Path repoDir, Workspace workspace,
                           SqliteSessionService sessions, SqliteCandidateService candidates,
                           EvolutionEngine evolution) {
    }

    private Harness build() throws Exception {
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("evo.db"));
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
        providers.register(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"implemented greet()\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"greet() present\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String hello() { return \\\"Yo\\\"; } }\"}}",
                "{\"final\":\"implemented hello()\"}",
                "{\"verdict\":\"FAIL\",\"findings\":\"wrong method name\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"use greet()\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, contextEngine, sessions);
        SqliteCandidateService candidates = new SqliteCandidateService(db);
        EvolutionEngine evolution = new EvolutionEngine(loop,
                new EvaluationEngine(providers, router), agentEngine, bus,
                () -> candidates, () -> sessions, () -> workspaces, git,
                temp.resolve("isolation"));
        return new Harness(git, repoDir, workspace, sessions, candidates, evolution);
    }

    private String evolveOnce(Harness h) {
        var session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "evo", h.workspace().id(), null, null, null, null));
        h.sessions().transition(session.getId(),
                eu.kalafatic.evocode.core.model.SessionState.RUNNING);
        h.evolution().evolve(new EvolutionEngine.EvolutionRequest(
                session.getId(), null, "Add a greet() method to Greeter.", h.workspace(),
                h.repoDir(), List.of("Minimal modification", "Alternative method name"),
                "fake", "fake-model", AgentRole.MAIN, 2));
        return session.getId();
    }

    @Test
    void twoCandidatesAreIsolatedEvaluatedAndSelected() throws Exception {
        Harness h = build();
        String sessionId = evolveOnce(h);

        var stored = h.candidates().listBySession(sessionId);
        assertEquals(2, stored.size(), stored.toString());
        assertEquals(1, h.candidates().latestRound(sessionId));

        Candidate c1 = stored.get(0);
        Candidate c2 = stored.get(1);
        assertNotEquals(c1.worktreeRoot(), c2.worktreeRoot());
        String f1 = Files.readString(Path.of(c1.worktreeRoot(), "src/Greeter.java"));
        String f2 = Files.readString(Path.of(c2.worktreeRoot(), "src/Greeter.java"));
        assertTrue(f1.contains("greet()"), f1);
        assertTrue(f2.contains("hello()"), f2);
        assertNotEquals(f1, f2, "candidates must not contaminate each other's source state");

        assertTrue(stored.stream().anyMatch(c -> c.state().equals(Candidate.SELECTED)),
                stored.toString());
        assertTrue(stored.stream().anyMatch(c -> c.state().equals(Candidate.REJECTED)),
                stored.toString());
    }

    @Test
    void winnerIntegratesSafelyIntoBaseline() throws Exception {
        Harness h = build();
        String sessionId = evolveOnce(h);

        var result = h.evolution().integrateWinner(sessionId, 1, h.repoDir());
        assertTrue(result.integrated(), result.reason());

        // The winner's change is now in the original project.
        String baseline = Files.readString(h.repoDir().resolve("src/Greeter.java"));
        assertTrue(baseline.contains("greet()"), baseline);

        var winner = h.candidates().listByRound(sessionId, 1).stream()
                .filter(c -> c.state().equals(Candidate.INTEGRATED)).findFirst().orElseThrow();
        assertEquals(Candidate.INTEGRATED, winner.state());
    }

    @Test
    void integrationRefusesWhenBaselineChanged() throws Exception {
        Harness h = build();
        String sessionId = evolveOnce(h);

        // The baseline changes after the candidate branched (e.g. another task committed).
        Files.writeString(h.repoDir().resolve("src/NewFile.java"), "public class NewFile {}\n");
        h.git().commit(h.repoDir(), "external change", "T", "t@example.org");

        var result = h.evolution().integrateWinner(sessionId, 1, h.repoDir());
        assertFalse(result.integrated(), "integration must refuse when the baseline changed");
        assertTrue(result.reason().contains("baseline changed"), result.reason());
    }

    @Test
    void integrationPreservesUnrelatedChangesAndIsIdempotent() throws Exception {
        Harness h = build();
        String sessionId = evolveOnce(h);

        // An unrelated, uncommitted user change exists in the baseline.
        Files.writeString(h.repoDir().resolve("src/UserNote.txt"), "user note\n");

        var first = h.evolution().integrateWinner(sessionId, 1, h.repoDir());
        assertTrue(first.integrated(), first.reason());
        assertTrue(Files.readString(h.repoDir().resolve("src/Greeter.java")).contains("greet()"));
        // The unrelated user change is preserved untouched.
        assertEquals("user note\n", Files.readString(h.repoDir().resolve("src/UserNote.txt")));

        // A repeat integration request is idempotent: no duplicate work, still integrated.
        var second = h.evolution().integrateWinner(sessionId, 1, h.repoDir());
        assertTrue(second.integrated(), second.reason());
        assertEquals("already integrated", second.reason());
    }

    @Test
    void acceptedInterventionReplansAffectedCandidate() throws Exception {
        Harness h = build();
        String sessionId = evolveOnce(h);

        var winner = h.candidates().listByRound(sessionId, 1).stream()
                .filter(c -> c.state().equals(Candidate.SELECTED)).findFirst().orElseThrow();

        var intervention = new eu.kalafatic.evocode.core.model.Intervention(
                java.util.UUID.randomUUID().toString(), sessionId,
                eu.kalafatic.evocode.core.model.Intervention.CHANGE_REQUEST,
                "use a different approach", "src/Greeter.java@rev-1", winner.id(), null,
                eu.kalafatic.evocode.core.model.Intervention.ACCEPTED, "REPLAN", null,
                Instant.now(), Instant.now());

        List<String> affected = h.evolution().applyIntervention(intervention);
        assertEquals(List.of(winner.id()), affected);
        assertEquals(Candidate.PROPOSED,
                h.candidates().get(winner.id()).orElseThrow().state(),
                "an accepted REPLAN intervention must actually re-plan the affected candidate");
    }
}
