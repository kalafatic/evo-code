package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.config.routing.ModelSelection;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.intelligence.ProgressSnapshot;
import eu.kalafatic.evocode.core.model.ChangeSet;
import eu.kalafatic.evocode.core.model.FileChange;
import eu.kalafatic.evocode.core.model.FileChangeStatus;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.intelligence.AdaptiveHarnessCoordinator;
import eu.kalafatic.evocode.harness.intelligence.ProgressTracker;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unified adaptive intelligence: pressure/budget gating, semantic progress, deterministic
 * hard gates, instruction provenance/conflicts and delegated child context isolation.
 */
class UnifiedAdaptiveIntelligenceTest {

    @TempDir
    Path temp;

    private final AdaptiveHarnessCoordinator coordinator =
            new AdaptiveHarnessCoordinator(() -> null, () -> null);

    private Session session(String id, Integer pressure) {
        return Session.builder().id(id).title("t").workspaceId("ws")
                .state(eu.kalafatic.evocode.core.model.SessionState.CREATED)
                .metadata(pressure == null ? Map.of()
                        : Map.of(AdaptiveHarnessCoordinator.PRESSURE_KEY,
                                String.valueOf(pressure)))
                .build();
    }

    private Workspace workspace() {
        return new Workspace("ws", "ws", WorkspaceMode.LOCAL, temp.toString(), List.of(),
                Instant.now());
    }

    @Test
    void pressureZeroPreservesDirectPathWithNoEvolutionaryWork() {
        AdaptiveHarnessCoordinator.Assessment assessment = coordinator.assess(
                session("s0", null), "Optimize performance of the parser and compare at least "
                        + "two approaches.", workspace());
        assertEquals(0, assessment.decision().evolutionPressure());
        assertTrue(assessment.decision().strategy() != ExecutionStrategy.EXPLORATORY);
        assertTrue(assessment.explorationApproaches().isEmpty());
        assertEquals(ExplorationBudget.STATUS_INACTIVE, assessment.budget().status());
        assertEquals("PRESSURE_ZERO", assessment.budget().stopReason());
        assertEquals(0, assessment.budget().maxCandidates());
        // Default pressure is 0 even without metadata.
        assertEquals(0, coordinator.evolutionPressure(session("s0b", null)));
    }

    @Test
    void pressureBandsExploreOnlyStrongOpportunitiesAndStillDeclineWeakOnes() {
        String strong = "Optimize performance of the parser and compare at least two approaches.";
        AdaptiveHarnessCoordinator.Assessment p25 = coordinator.assess(
                session("s25", 25), strong, workspace());
        assertTrue(p25.decision().strategy() != ExecutionStrategy.EXPLORATORY,
                "pressure 25 explores only unusually strong opportunities");
        assertEquals(ExplorationBudget.STATUS_INACTIVE, p25.budget().status());
        assertFalse(p25.budget().stopReason().isBlank());

        AdaptiveHarnessCoordinator.Assessment p50 = coordinator.assess(
                session("s50", 50), strong, workspace());
        assertEquals(ExecutionStrategy.EXPLORATORY, p50.decision().strategy());
        assertEquals(ExplorationBudget.STATUS_ACTIVE, p50.budget().status());
        assertFalse(p50.explorationApproaches().isEmpty());
        assertTrue(p50.budget().maxCandidates() >= 2);

        AdaptiveHarnessCoordinator.Assessment p100Weak = coordinator.assess(
                session("s100", 100), "Explain what this README says.", workspace());
        assertTrue(p100Weak.decision().strategy() != ExecutionStrategy.EXPLORATORY,
                "pressure 100 must still decline pointless exploration");
        assertEquals(ExplorationBudget.STATUS_INACTIVE, p100Weak.budget().status());
        assertTrue(p100Weak.explorationApproaches().isEmpty());
    }

    @Test
    void reassessmentAfterFailureRecoversWithoutLosingIntentHistory() {
        Session s = session("s-rec", 0);
        AdaptiveHarnessCoordinator.Assessment initial = coordinator.assess(s,
                "Implement a cache and refactor the parser to deduplicate repeated helpers.",
                workspace());
        AdaptiveHarnessCoordinator.Assessment recovered = coordinator.reassess(s,
                "Implement a cache and refactor the parser to deduplicate repeated helpers.",
                workspace(), "stagnation", true, true);
        assertTrue(List.of(ExecutionStrategy.RECOVERY, ExecutionStrategy.ITERATIVE,
                ExecutionStrategy.EXPLORATORY).contains(recovered.decision().strategy()));
        assertEquals("RECOVERY_REQUESTED", recovered.intent().status());
        assertTrue(recovered.intent().complexity() >= initial.intent().complexity());
        assertTrue(recovered.decision().reason().contains("stagnation"));
        assertTrue(recovered.decision().reason().contains("pressure=0"));
    }

    @Test
    void progressTrackerDistinguishesRealProgressFromRepeatedActivity() {
        var db = new eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager(
                temp.resolve("progress.db"));
        new eu.kalafatic.evocode.persistence.db.SchemaMigrationService(db).migrate();
        var store = new eu.kalafatic.evocode.persistence.service
                .SqliteAdaptiveIntelligenceService(db);
        ProgressTracker tracker = new ProgressTracker();
        List<ChangeSet> v1 = List.of(changeSet("v1", "abc"));
        List<ChangeSet> v2 = List.of(changeSet("v2", "changed"));
        ProgressSnapshot s1 = tracker.record(store, "s", v1, null, "NEEDS_REWORK",
                "fix compile", 1, false, true, 2, "ws");
        assertEquals(1, s1.sequence());
        assertTrue(s1.signals().contains("INITIAL_STATE"));
        assertEquals(ProgressSnapshot.ACTION_REPLAN, s1.action());

        // Same findings, same changes: no meaningful progress.
        ProgressSnapshot s2 = tracker.record(store, "s", v1, null, "NEEDS_REWORK",
                "fix compile", 1, false, true, 2, "ws");
        assertEquals(1, s2.noProgressCount());
        assertTrue(s2.signals().contains("NO_PROGRESS"));

        ProgressSnapshot s3 = tracker.record(store, "s", v1, null, "NEEDS_REWORK",
                "fix compile", 1, false, true, 2, "ws");
        assertEquals(2, s3.noProgressCount());
        assertEquals(ProgressSnapshot.ACTION_CHANGE_STRATEGY, s3.action());

        // Actual workspace change resets no-progress and signals SOURCE_CHANGED.
        ProgressSnapshot s4 = tracker.record(store, "s", v2, null, "PASS", "ok", 2, true,
                false, 2, "ws");
        assertEquals(0, s4.noProgressCount());
        assertTrue(s4.signals().contains("SOURCE_CHANGED"));
        assertEquals(ProgressSnapshot.ACTION_STOP, s4.action());
    }

    private ChangeSet changeSet(String id, String diff) {
        return new ChangeSet(id, "session", "repo", "change",
                List.of(new FileChange("src/A.java", null, FileChangeStatus.MODIFIED,
                        List.of(), diff)), Instant.now());
    }

    @Test
    void deterministicHardGateCannotBeOverriddenByModelPass() {
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new FakeLlmProvider(
                "{\"verdict\":\"PASS\",\"findings\":\"looks good\",\"confidence\":\"high\","
                        + "\"recommendedAction\":\"none\"}"));
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");
        EvaluationEngine evaluator = new EvaluationEngine(providers, router);
        ModelSelection selection = new ModelSelection("fake", "fake-model");

        EvaluationEngine.Evidence failedBuild = new EvaluationEngine.Evidence(
                "task", "summary", "changes", "build=FAILED; test=NOT_PROVIDED",
                "t1", "ws", "FAILED", "NOT_PROVIDED", "NOT_PROVIDED", List.of(),
                List.of("src/A.java"), List.of(), List.of(), List.of("ref"));
        EvaluationEngine.Evaluation verdict = evaluator.evaluateWith(failedBuild, selection);
        assertEquals(EvaluationEngine.Verdict.FAIL, verdict.verdict());
        assertFalse(verdict.accepted());
        assertTrue(verdict.findings().contains("hard gate"));

        EvaluationEngine.Evidence passing = new EvaluationEngine.Evidence(
                "task", "summary", "changes", "build=SUCCESS; test=SUCCESS",
                "t2", "ws", "SUCCESS", "SUCCESS", "NOT_PROVIDED",
                List.of("security: passed"), List.of("src/A.java"), List.of(), List.of(),
                List.of("ref"));
        assertEquals(EvaluationEngine.Verdict.PASS,
                evaluator.evaluateWith(passing, selection).verdict());

        EvaluationEngine.Evidence unexpected = new EvaluationEngine.Evidence(
                "task", "summary", "changes", "build=SUCCESS; test=SUCCESS",
                "t3", "ws", "SUCCESS", "SUCCESS", "NOT_PROVIDED", List.of(),
                List.of("src/A.java"), List.of("unexpected.txt"), List.of(), List.of("ref"));
        assertEquals(EvaluationEngine.Verdict.FAIL,
                evaluator.evaluateWith(unexpected, selection).verdict());
    }

    @Test
    void instructionSourcesAreLoadedWithProvenanceAndConflictsAreDetected() throws Exception {
        Path root = temp.resolve("proj");
        Files.createDirectories(root.resolve(".evo-code"));
        Files.writeString(root.resolve("AGENTS.md"), "Always run tests.\n");
        Files.writeString(root.resolve(".evo-code").resolve("instructions.md"),
                "Do not commit automatically.\n");
        Path global = temp.resolve("global.md");
        Files.writeString(global, "Always commit after changes.\n");
        String old = System.getProperty("evo-code.instructions.global");
        System.setProperty("evo-code.instructions.global", global.toString());
        try {
            ContextEngine engine = new ContextEngine(null);
            Workspace ws = new Workspace("ws", "ws", WorkspaceMode.LOCAL, root.toString(),
                    List.of(), Instant.now());
            var sources = engine.loadInstructionSources(ws, session("s-ctx", null));
            assertEquals(3, sources.size());
            assertEquals("GLOBAL_RULE", sources.get(0).kind());
            assertTrue(sources.stream().anyMatch(s -> s.path().endsWith("AGENTS.md")
                    && "PROJECT_INSTRUCTION".equals(s.kind())));
            List<String> conflicts = engine.detectInstructionConflicts(sources);
            assertFalse(conflicts.isEmpty());
            assertTrue(conflicts.get(0).contains("GLOBAL_RULE"));
            String prompt = engine.buildSystemPrompt(ws, session("s-ctx", null), "task",
                    List.of(), sources);
            assertTrue(prompt.contains("provenance="));
            assertTrue(prompt.contains("Always run tests."));
        } finally {
            if (old == null) {
                System.clearProperty("evo-code.instructions.global");
            } else {
                System.setProperty("evo-code.instructions.global", old);
            }
        }
    }

    @Test
    void delegatedChildContextIsIndependentAndBounded() {
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> { });
        InMemoryWorkspaceService workspaces = new InMemoryWorkspaceService(bus);
        InMemorySessionService sessions = new InMemorySessionService(bus, workspaces);
        Workspace ws = workspaces.createWorkspace("ws", WorkspaceMode.LOCAL, temp.toString());
        Session parent = sessions.createSession(new SessionService.CreateSessionRequest(
                "parent", ws.id(), null, null, null, null));
        sessions.appendMessage(parent.getId(), MessageRole.USER, "PARENT_SECRET_HISTORY");
        sessions.appendMessage(parent.getId(), MessageRole.ASSISTANT, "PARENT_REPLY_SECRET");

        FakeLlmProvider provider = new FakeLlmProvider("{\"final\":\"child done\"}");
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine, registry,
                new ContextEngine(null), sessions);

        Map<String, Object> services = new HashMap<>();
        services.put("isolatedContext", true);
        services.put("isolatedContextBrief", "Role: TESTER\nDelegated task: verify only.\n");
        ToolCallingAgentLoop.Outcome outcome = loop.run(ws,
                sessions.getSession(parent.getId()).orElseThrow(), "DELEGATED TASK",
                "fake", "fake-model", services, () -> false);
        assertTrue(outcome.success());
        ChatMessage combined = provider.requests().get(0).messages().get(0);
        String promptText = provider.requests().get(0).messages().stream()
                .map(ChatMessage::content).reduce("", (a, b) -> a + "\n" + b);
        assertNotNull(combined);
        assertTrue(promptText.contains("Delegated child context"));
        assertTrue(promptText.contains("verify only"));
        assertFalse(promptText.contains("PARENT_SECRET_HISTORY"),
                "child must not inherit parent conversation history");
        assertFalse(promptText.contains("PARENT_REPLY_SECRET"),
                "child must not inherit parent assistant history");
    }
}
