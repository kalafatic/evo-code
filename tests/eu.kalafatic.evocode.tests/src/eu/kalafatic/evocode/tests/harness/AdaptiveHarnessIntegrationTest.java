package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.intelligence.HypothesisRecord;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.Intervention;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.evolution.EvolutionEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.intervention.InterventionProcessor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteAdaptiveIntelligenceService;
import eu.kalafatic.evocode.persistence.service.SqliteCandidateService;
import eu.kalafatic.evocode.persistence.service.SqliteExperienceService;
import eu.kalafatic.evocode.persistence.service.SqliteInterventionService;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Production integration of the unified adaptive harness into the existing
 * SessionExecutor/ToolCallingAgentLoop runtime, including pressure gating, durable
 * intelligence records, intervention-driven replanning and exploratory execution.
 */
class AdaptiveHarnessIntegrationTest {

    @TempDir
    Path temp;

    private record Harness(SessionExecutor executor, SqliteSessionService sessions,
                           SqliteAdaptiveIntelligenceService intelligence,
                           SqliteCandidateService candidates,
                           SqliteInterventionService interventions,
                           SqliteProcessService processes, Workspace workspace,
                           Path repoDir, FakeLlmProvider provider,
                           InterventionProcessor interventionProcessor) {
    }

    private Harness build(FakeLlmProvider provider, boolean withEvolution) throws Exception {
        Path root = temp.resolve("ws-" + UUID.randomUUID());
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("adaptive-"
                + UUID.randomUUID() + ".db"));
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
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel(provider.providerId(), "fake-model");

        SqliteAdaptiveIntelligenceService intelligence =
                new SqliteAdaptiveIntelligenceService(db);
        SqliteCandidateService candidates = new SqliteCandidateService(db);
        SqliteInterventionService interventions = new SqliteInterventionService(db);
        SqliteProcessService processes = new SqliteProcessService(db);
        SqliteExperienceService experience = new SqliteExperienceService(db);

        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine, registry,
                contextEngine, sessions);
        loop.setIntelligenceSupplier(() -> intelligence);
        SessionExecutor executor = new SessionExecutor(sessions, workspaces,
                new InMemoryReviewService(), providers, router, ops, null, agentEngine, loop,
                new ChangeManager(ops), bus);
        executor.setEvaluationEngine(new EvaluationEngine(providers, router));
        executor.setProcessSupplier(() -> processes);
        executor.setExperienceSupplier(() -> experience);
        executor.setIntelligenceSupplier(() -> intelligence);
        executor.setInterventionSupplier(() -> interventions);
        if (withEvolution) {
            EvolutionEngine evolution = new EvolutionEngine(loop,
                    new EvaluationEngine(providers, router), agentEngine, bus,
                    () -> candidates, () -> sessions, () -> workspaces, git,
                    temp.resolve("isolation-" + UUID.randomUUID()));
            evolution.setToolEngineSupplier(() -> toolEngine);
            executor.setEvolutionSupplier(() -> evolution);
        }
        return new Harness(executor, sessions, intelligence, candidates, interventions,
                processes, workspace, repoDir, provider,
                new InterventionProcessor(() -> interventions, bus));
    }

    @Test
    void pressureZeroRunsDirectPathAndPersistsUnifiedIntelligenceWithoutCandidates()
            throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"Added greet() method.\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"greet() present\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}");
        Harness h = build(provider, false);
        Session session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "direct", h.workspace().id(), null, null, null, null));
        h.executor().submit(session.getId(), "Add a Greeter class to the project.");
        await(h.sessions(), session.getId());

        assertEquals(SessionState.WAITING_FOR_APPROVAL,
                h.sessions().getSession(session.getId()).orElseThrow().getState());
        assertTrue(h.intelligence().latestIntent(session.getId()).isPresent());
        var decisions = h.intelligence().strategyDecisions(session.getId());
        assertEquals(1, decisions.size());
        assertEquals(0, decisions.get(0).evolutionPressure());
        assertEquals(ExecutionStrategy.DIRECT, decisions.get(0).strategy());
        var budget = h.intelligence().latestBudget(session.getId()).orElseThrow();
        assertEquals(ExplorationBudget.STATUS_INACTIVE, budget.status());
        assertEquals("PRESSURE_ZERO", budget.stopReason());
        assertTrue(h.candidates().listBySession(session.getId()).isEmpty(),
                "pressure 0 must not launch candidate evolution");
        assertFalse(h.intelligence().planRevisions(session.getId()).isEmpty());
        assertFalse(h.intelligence().hypotheses(session.getId()).isEmpty());
        assertTrue(h.intelligence().hypotheses(session.getId()).stream()
                .anyMatch(x -> HypothesisRecord.SUPPORTED.equals(x.status())));
        assertFalse(h.intelligence().progress(session.getId()).isEmpty());
        assertFalse(h.intelligence().contextSnapshots(session.getId()).isEmpty());
        // Exactly one implementer/evaluator exchange: no exploratory overhead.
        long assistantCalls = provider.requests().stream()
                .filter(r -> r.messages().stream().anyMatch(m -> m.role()
                        == MessageRole.USER))
                .count();
        assertTrue(assistantCalls <= 3, "unexpected extra model calls: " + assistantCalls);
        assertTrue(provider.requests().size() == 3, "no exploratory overhead expected");
    }

    @Test
    void acceptedReplanInterventionIsAppliedAndPreservesPlanHistory() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"Reused TokenManager.\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"verified\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}");
        Harness h = build(provider, false);
        Session session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "replan", h.workspace().id(), null, null, null, null));
        Intervention intervention = h.interventions().record(new Intervention(
                UUID.randomUUID().toString(), session.getId(), Intervention.CHANGE_REQUEST,
                "Use the existing TokenManager instead of introducing a new one.",
                "src/TokenManager.java@rev-1", null, null, Intervention.RECEIVED, null, null,
                Instant.now(), null));
        h.interventionProcessor().process(intervention);

        h.executor().submit(session.getId(), "Add a Greeter class to the project.");
        await(h.sessions(), session.getId());
        assertEquals(SessionState.WAITING_FOR_APPROVAL,
                h.sessions().getSession(session.getId()).orElseThrow().getState());

        var process = h.processes().getProcess(session.getId()).orElseThrow();
        assertTrue(h.processes().decisionsOf(process.id()).stream()
                .anyMatch(d -> "INTERVENTION_APPLIED".equals(d.kind())
                        && d.summary().contains(intervention.id())));
        assertTrue(h.intelligence().planRevisions(session.getId()).stream()
                .anyMatch(r -> "INTERVENTION_REPLAN".equals(r.reason())));
        String combined = provider.requests().stream()
                .flatMap(r -> r.messages().stream())
                .map(eu.kalafatic.evocode.config.provider.ChatMessage::content)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(combined.contains("Use the existing TokenManager"),
                "accepted REPLAN intervention must reach the implementing agent");
    }

    @Test
    void pressure100RunsBoundedExplorationThroughExistingEvolutionEngine() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                // Candidate 1 (generation 1, accepted with limitations)
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"candidate 1 implemented greet()\"}",
                "{\"verdict\":\"PASS_WITH_LIMITATIONS\",\"findings\":\"candidate 1 valid with limitations\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"resolve limitations\"}",
                // Candidate 2 (generation 1, accepted with limitations)
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String hello() { return \\\"Yo\\\"; } }\"}}",
                "{\"final\":\"candidate 2 implemented hello()\"}",
                "{\"verdict\":\"PASS_WITH_LIMITATIONS\",\"findings\":\"candidate 2 valid with limitations\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"resolve limitations\"}",
                // Candidate 3 (generation 2 refinement resolves the limitations)
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String hi() { return \\\"Hello\\\"; } }\"}}",
                "{\"final\":\"candidate 3 implemented hi()\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"candidate 3 valid with limitations resolved\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}",
                // Final independent evaluation of the integrated result
                "{\"verdict\":\"PASS\",\"findings\":\"integrated result verified\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}");
        Harness h = build(provider, true);
        Session session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "explore", h.workspace().id(), null, null, null, null));
        h.sessions().updateMetadata(session.getId(), java.util.Map.of(
                "evolution.pressure", "100"));
        h.executor().submit(session.getId(),
                "Optimize performance of the Greeter implementation and compare at least "
                        + "two approaches.");
        await(h.sessions(), session.getId());

        assertEquals(SessionState.WAITING_FOR_APPROVAL,
                h.sessions().getSession(session.getId()).orElseThrow().getState(),
                h.sessions().listMessages(session.getId()).toString());
        var decisions = h.intelligence().strategyDecisions(session.getId());
        assertTrue(decisions.stream().anyMatch(d -> d.strategy()
                == ExecutionStrategy.EXPLORATORY && d.evolutionPressure() == 100));
        var budget = h.intelligence().latestBudget(session.getId()).orElseThrow();
        assertEquals(ExplorationBudget.STATUS_COMPLETED, budget.status());
        assertEquals("SELECTED_CANDIDATE", budget.stopReason());
        assertEquals(3, budget.usedCandidates());
        List<Candidate> candidates = h.candidates().listBySession(session.getId());
        assertEquals(3, candidates.size(), "pressure 100 must produce 3 bounded candidates");
        assertTrue(candidates.stream().anyMatch(c -> Candidate.SELECTED.equals(c.state())
                || Candidate.INTEGRATED.equals(c.state())));
        assertNotNull(h.intelligence().latestIntent(session.getId()).orElse(null));
        // Baseline contains the selected candidate's implementation.
        String baseline = Files.readString(h.repoDir().resolve("src/Greeter.java"));
        assertTrue(baseline.contains("greet()") || baseline.contains("hello()")
                || baseline.contains("hi()"), baseline);
    }

    @Test
    void exploratoryFailureFallsBackExplicitlyAndReconcilesBudgetAndPlan() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"Standard fallback implementation.\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"standard fallback verified\","
                        + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}");
        Harness h = build(provider, true);
        h.executor().setEvolutionSupplier(() -> {
            throw new RuntimeException("simulated exploration failure");
        });
        Session session = h.sessions().createSession(new SessionService.CreateSessionRequest(
                "fallback", h.workspace().id(), null, null, null, null));
        h.sessions().updateMetadata(session.getId(), java.util.Map.of(
                "evolution.pressure", "100"));
        h.executor().submit(session.getId(),
                "Optimize performance of the Greeter implementation and compare at least "
                        + "two approaches.");
        await(h.sessions(), session.getId());

        assertEquals(SessionState.WAITING_FOR_APPROVAL,
                h.sessions().getSession(session.getId()).orElseThrow().getState(),
                h.sessions().listMessages(session.getId()).toString());
        assertTrue(h.candidates().listBySession(session.getId()).isEmpty());
        var budget = h.intelligence().latestBudget(session.getId()).orElseThrow();
        assertTrue(budget.stopReason().startsWith("EXPLORATION_FAILED:"),
                budget.stopReason());
        assertTrue(budget.stopReason().contains("simulated exploration failure"),
                budget.stopReason());
        assertEquals(ExplorationBudget.STATUS_EXHAUSTED, budget.status());
        assertTrue(h.intelligence().planRevisions(session.getId()).stream()
                .anyMatch(r -> "EXPLORATION_FAILED_FALLBACK".equals(r.reason())));
        assertTrue(h.sessions().listMessages(session.getId()).stream()
                .anyMatch(m -> m.content() != null
                        && m.content().contains("[EXPLORATORY FALLBACK]")));
        String baseline = Files.readString(h.repoDir().resolve("src/Greeter.java"));
        assertTrue(baseline.contains("greet()"), baseline);
    }

    private static void await(SqliteSessionService sessions, String id)
            throws InterruptedException {
        for (int i = 0; i < 400; i++) {
            SessionState state = sessions.getSession(id).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                return;
            }
            Thread.sleep(50);
        }
    }
}
