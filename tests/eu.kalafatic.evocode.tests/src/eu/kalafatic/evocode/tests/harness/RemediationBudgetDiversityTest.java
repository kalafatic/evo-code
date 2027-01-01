package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.ChangeSet;
import eu.kalafatic.evocode.core.model.Experience;
import eu.kalafatic.evocode.core.model.FileChange;
import eu.kalafatic.evocode.core.model.FileChangeStatus;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.evolution.CandidateDiversityAnalyzer;
import eu.kalafatic.evocode.harness.evolution.EvolutionEngine;
import eu.kalafatic.evocode.harness.intelligence.AdaptiveHarnessCoordinator;
import eu.kalafatic.evocode.harness.intelligence.ExplorationBudgetTracker;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteCandidateService;
import eu.kalafatic.evocode.persistence.service.SqliteExperienceService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Remediation regression coverage: RC-6 transaction/fallback, RC-7 live budget accounting,
 * RC-8 reasoning-only diagnostics, RC-9 semantic diversity/duplicate rejection, selection
 * evidence, and adaptive strategy quality.
 */
class RemediationBudgetDiversityTest {

    @TempDir
    Path temp;

    private ExplorationBudget budget(int maxCandidates, int maxRequests, long maxTokens,
                                     long maxElapsed) {
        return new ExplorationBudget("budget-1", "s1", 50, maxCandidates, 1, 1,
                maxRequests, maxTokens, maxElapsed, 85, 0, 0, 0, 0, 0, 0, 0, 0,
                ExplorationBudget.STATUS_ACTIVE, "", 1000L, 1000L);
    }

    @Test
    void budgetTrackerEnforcesExactLimitsAndRecordsActualUsage() {
        AtomicLong clock = new AtomicLong(10_000L);
        ExplorationBudgetTracker requests = new ExplorationBudgetTracker(
                budget(1, 1, 1000L, 10L), clock::get);
        assertTrue(requests.tryStartCandidate());
        requests.beginModelAttempt();
        requests.recordModelUsage(10, 5, 2);
        assertEquals(ExplorationBudgetTracker.STOP_MODEL_REQUESTS, requests.checkLimit());
        assertTrue(requests.isExhausted());
        ExplorationBudget snap = requests.snapshot();
        assertEquals(1, snap.usedModelRequests());
        assertEquals(10, snap.usedPromptTokens());
        assertEquals(5, snap.usedCompletionTokens());
        assertEquals(2, snap.usedReasoningTokens());
        assertEquals(15, snap.usedTokens());
        assertEquals(ExplorationBudget.STATUS_EXHAUSTED, snap.status());
        assertEquals(ExplorationBudgetTracker.STOP_MODEL_REQUESTS, snap.stopReason());

        ExplorationBudgetTracker tokens = new ExplorationBudgetTracker(
                budget(1, 5, 15L, 10L), clock::get);
        tokens.beginModelAttempt();
        tokens.recordModelUsage(10, 4, 0);
        assertTrue(tokens.checkLimit().isEmpty());
        tokens.recordModelUsage(0, 1, 0);
        assertEquals(ExplorationBudgetTracker.STOP_TOKENS, tokens.checkLimit());
        assertEquals(15, tokens.snapshot().usedTokens());

        ExplorationBudgetTracker elapsed = new ExplorationBudgetTracker(
                budget(1, 5, 1000L, 10L), clock::get);
        clock.set(20_100L);
        assertEquals(ExplorationBudgetTracker.STOP_ELAPSED, elapsed.checkLimit());
        assertEquals(ExplorationBudgetTracker.STOP_ELAPSED, elapsed.snapshot().stopReason());

        ExplorationBudgetTracker candidates = new ExplorationBudgetTracker(
                budget(1, 5, 1000L, 10L), clock::get);
        assertTrue(candidates.tryStartCandidate());
        assertFalse(candidates.tryStartCandidate());
        assertEquals(ExplorationBudgetTracker.STOP_CANDIDATES, candidates.stopReason());
        assertEquals(1, candidates.snapshot().usedCandidates());
    }

    @Test
    void diversityAnalyzerDetectsEquivalentSemanticChangesAndDistinguishesAlgorithms() {
        Path root = temp.resolve("diversity");
        Path src = root.resolve("src/main/java/bench");
        try {
            Files.createDirectories(src);
            Files.writeString(src.resolve("NumberUtils.java"),
                    "package bench; // c2\npublic class NumberUtils {\n"
                            + "  public static int sumInclusive(int start, int end) {\n"
                            + "    if (start > end) return 0;\n"
                            + "    long count = (long) end - start + 1;\n"
                            + "    long sum = count * (start + (long) end) / 2;\n"
                            + "    return (int) sum;\n  }\n}\n");
            Workspace ws = new Workspace("ws", "ws", WorkspaceMode.LOCAL, root.toString(),
                    List.of(), Instant.now());
            ChangeSet cs = new ChangeSet("cs", "s", "r", "change", List.of(
                    new FileChange("src/main/java/bench/NumberUtils.java", null,
                            FileChangeStatus.MODIFIED, List.of())), Instant.now());
            CandidateDiversityAnalyzer.Snapshot first =
                    CandidateDiversityAnalyzer.snapshot(ws, List.of(cs));
            String equivalent = "package bench;\npublic class NumberUtils {\n"
                    + "// different comment and operand order\n"
                    + "  public static int sumInclusive(int start, int end) {\n"
                    + "    if (start > end) return 0;\n"
                    + "    long count = (long) end - start + 1;\n"
                    + "    long sum = ((long) start + end) * count / 2;\n"
                    + "    return (int) sum;\n  }\n}\n";
            Files.writeString(src.resolve("NumberUtils.java"), equivalent);
            CandidateDiversityAnalyzer.Snapshot second =
                    CandidateDiversityAnalyzer.snapshot(ws, List.of(cs));
            assertTrue(CandidateDiversityAnalyzer.isDuplicate(first, second),
                    "equivalent implementations should be duplicates; similarity="
                            + CandidateDiversityAnalyzer.similarity(first, second));

            Files.writeString(src.resolve("NumberUtils.java"),
                    "package bench;\npublic class NumberUtils {\n"
                            + "  public static int sumInclusive(int start, int end) {\n"
                            + "    if (start > end) return 0;\n"
                            + "    int sum = 0;\n"
                            + "    for (int i = start; i <= end; i++) { sum += i; }\n"
                            + "    return sum;\n  }\n}\n");
            CandidateDiversityAnalyzer.Snapshot different =
                    CandidateDiversityAnalyzer.snapshot(ws, List.of(cs));
            assertFalse(CandidateDiversityAnalyzer.isDuplicate(first, different),
                    "loop vs closed-form should not be duplicate; similarity="
                            + CandidateDiversityAnalyzer.similarity(first, different));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final class EngineFixture {
        final JGitEngine git = new JGitEngine();
        final Path root;
        final Path repoDir;
        final Workspace workspace;
        final SqliteSessionService sessions;
        final SqliteCandidateService candidates;
        final EvolutionEngine engine;
        final FakeLlmProvider provider;

        EngineFixture(Path temp, FakeLlmProvider provider) throws Exception {
            this.provider = provider;
            root = temp.resolve("ws-" + UUID.randomUUID());
            Files.createDirectories(root);
            repoDir = root.resolve("project");
            git.init(repoDir);
            Files.writeString(repoDir.resolve("README.md"), "# Project\n");
            Files.createDirectories(repoDir.resolve("src"));
            Files.writeString(repoDir.resolve("src/Greeter.java"), "public class Greeter {}\n");
            git.commit(repoDir, "seed", "T", "t@example.org");
            InMemoryEventBus bus = new InMemoryEventBus(null, t -> { });
            SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("eng-"
                    + UUID.randomUUID() + ".db"));
            new SchemaMigrationService(db).migrate();
            SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
            sessions = new SqliteSessionService(db, bus, workspaces);
            workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                    root.toString());
            workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                    repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                    Instant.now()));
            RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
            RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);
            DefaultToolRegistry registry = new DefaultToolRegistry();
            registry.register(new WriteFileTool());
            ToolEngine toolEngine = new ToolEngine(registry, bus);
            AgentEngine agentEngine = new AgentEngine(bus);
            DefaultProviderRegistry providers = new DefaultProviderRegistry();
            providers.register(provider);
            DefaultModelRouter router = new DefaultModelRouter();
            router.setDefaultModel(provider.providerId(), "fake-model");
            ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                    registry, new ContextEngine(ops), sessions);
            candidates = new SqliteCandidateService(db);
            engine = new EvolutionEngine(loop, new EvaluationEngine(providers, router),
                    agentEngine, bus, () -> candidates, () -> sessions, () -> workspaces,
                    git, temp.resolve("iso-" + UUID.randomUUID()));
        }

        Session session() {
            var session = sessions.createSession(new SessionService.CreateSessionRequest(
                    "evo", workspace.id(), null, null, null, null));
            sessions.transition(session.getId(), SessionState.RUNNING);
            return session;
        }
    }

    @Test
    void evolutionRejectsDuplicateCandidateAndPersistsSelectionEvidence() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"candidate 1\"}",
                "{\"verdict\":\"PASS\",\"findings\":\"verified\",\"confidence\":\"high\","
                        + "\"recommendedAction\":\"none\"}",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"// cosmetic comment\\npublic class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"candidate 2\"}");
        EngineFixture h = new EngineFixture(temp, provider);
        Session session = h.session();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(2, 20, 100_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine.evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Optimize performance of Greeter with two approaches.",
                        h.workspace, h.repoDir, List.of("minimal in-place", "different design"),
                        "fake", "fake-model", AgentRole.MAIN, 2, 50,
                        tracker.initial(), tracker));
        assertEquals(2, outcomes.size());
        var candidates = h.candidates.listBySession(session.getId());
        Candidate selected = candidates.stream().filter(c -> Candidate.SELECTED.equals(c.state()))
                .findFirst().orElseThrow();
        Candidate duplicate = candidates.stream().filter(c -> "REJECTED_DUPLICATE"
                .equals(c.acceptanceStatus())).findFirst().orElseThrow();
        assertEquals(Candidate.REJECTED, duplicate.state());
        assertTrue(duplicate.evaluation().startsWith("REJECTED_DUPLICATE"),
                duplicate.evaluation());
        assertTrue(duplicate.fitnessJson().contains("duplicateOf"), duplicate.fitnessJson());
        assertTrue(selected.evaluation().contains("[selection: selected candidate "),
                selected.evaluation());
        assertTrue(selected.fitnessJson().contains("semanticSignature"),
                selected.fitnessJson());
        assertTrue(selected.experimentConfigJson().contains("selectionRationale"),
                selected.experimentConfigJson());
        assertEquals("DUPLICATE_CANDIDATE_NO_ADDITIONAL_VALUE", tracker.stopReason());
        assertEquals(2, tracker.usedCandidates());
        assertEquals(provider.requests().size(), tracker.usedModelRequests());
        assertTrue(tracker.usedTokens() > 0);

        // Reconcile path: an aborted round marks non-integrated candidates consistently.
        h.engine.reconcileFailedRound(session.getId(), "simulated transaction failure");
        Candidate reconciled = h.candidates.get(duplicate.id()).orElseThrow();
        assertEquals(Candidate.BUDGET_EXHAUSTED, reconciled.state());
        assertTrue(reconciled.evaluation().contains("exploration-aborted"),
                reconciled.evaluation());
        assertEquals(Candidate.BUDGET_EXHAUSTED,
                h.candidates.get(selected.id()).orElseThrow().state());
    }

    @Test
    void evolutionStopsAtActualModelRequestBudgetAndAccountsTokens() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}",
                "{\"final\":\"candidate 1\"}");
        EngineFixture h = new EngineFixture(temp, provider);
        Session session = h.session();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(2, 2, 100_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine.evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Optimize performance of Greeter with two approaches.",
                        h.workspace, h.repoDir, List.of("approach one", "approach two"),
                        "fake", "fake-model", AgentRole.MAIN, 2, 50,
                        tracker.initial(), tracker));
        assertEquals(1, outcomes.size(), "budget must stop before second candidate");
        assertEquals(Candidate.BUDGET_EXHAUSTED, outcomes.get(0).candidate().state());
        assertEquals(2, provider.requests().size(),
                "no provider request may exceed the request budget");
        assertEquals(2, tracker.usedModelRequests());
        assertTrue(tracker.usedTokens() > 0, "provider-reported tokens must be accounted");
        ExplorationBudget snap = tracker.snapshot();
        assertEquals(ExplorationBudget.STATUS_EXHAUSTED, snap.status());
        assertEquals(ExplorationBudgetTracker.STOP_MODEL_REQUESTS, snap.stopReason());
        assertEquals(2, snap.usedModelRequests());
        assertTrue(h.candidates.listBySession(session.getId()).stream()
                .noneMatch(c -> Candidate.SELECTED.equals(c.state())));

        // Zero-request budget must not start any candidate or provider call.
        FakeLlmProvider zeroProvider = new FakeLlmProvider("{\"final\":\"unused\"}");
        EngineFixture zero = new EngineFixture(temp, zeroProvider);
        Session zeroSession = zero.session();
        ExplorationBudgetTracker zeroTracker = new ExplorationBudgetTracker(
                budget(1, 0, 0L, 600L));
        List<EvolutionEngine.CandidateOutcome> zeroOutcomes = zero.engine.evolve(
                new EvolutionEngine.EvolutionRequest(zeroSession.getId(), null,
                        "Optimize performance of Greeter.", zero.workspace, zero.repoDir,
                        List.of("approach"), "fake", "fake-model", AgentRole.MAIN, 1, 50,
                        zeroTracker.initial(), zeroTracker));
        assertTrue(zeroOutcomes.isEmpty());
        assertEquals(0, zeroProvider.requests().size());
    }

    @Test
    void simplePerformanceTaskKeepsDirectPathAndArchitecturalApproachesAreDistinct() {
        AdaptiveHarnessCoordinator coordinator =
                new AdaptiveHarnessCoordinator(() -> null, () -> null);
        Session session = Session.builder().id("s-coord").title("t").workspaceId("w")
                .state(SessionState.CREATED).metadata(java.util.Map.of(
                        AdaptiveHarnessCoordinator.PRESSURE_KEY, "0")).build();
        Workspace workspace = new Workspace("w", "w", WorkspaceMode.LOCAL,
                temp.toString(), List.of(), Instant.now());
        String performanceTask = "Work only inside this Java Maven project. Optimize "
                + "performance of NumberUtils.sumInclusive in src/main/java/bench/NumberUtils.java "
                + "while preserving its inclusive-range behavior and compare at least two "
                + "implementation approaches. Keep tests unchanged and run mvn test.";
        AdaptiveHarnessCoordinator.Assessment direct = coordinator.assess(session,
                performanceTask, workspace);
        assertEquals(ExecutionStrategy.DIRECT, direct.decision().strategy(),
                "single-requirement deterministic performance task must not pay planning overhead at P0");
        assertEquals("PRESSURE_ZERO", direct.budget().stopReason());

        Session pressure50 = Session.builder().id("s-coord-50").title("t").workspaceId("w")
                .state(SessionState.CREATED).metadata(java.util.Map.of(
                        AdaptiveHarnessCoordinator.PRESSURE_KEY, "50")).build();
        AdaptiveHarnessCoordinator.Assessment explore = coordinator.assess(pressure50,
                performanceTask, workspace);
        assertEquals(ExecutionStrategy.EXPLORATORY, explore.decision().strategy());
        assertEquals(3, explore.explorationApproaches().size());
        assertEquals(3, explore.explorationApproaches().stream().distinct().count());
        assertTrue(explore.explorationApproaches().get(1).contains("Algorithmic/data-structure"),
                explore.explorationApproaches().toString());
        assertTrue(explore.explorationApproaches().get(0).contains("materially different"),
                explore.explorationApproaches().toString());

        Session pressure100 = Session.builder().id("s-coord-100").title("t").workspaceId("w")
                .state(SessionState.CREATED).metadata(java.util.Map.of(
                        AdaptiveHarnessCoordinator.PRESSURE_KEY, "100")).build();
        AdaptiveHarnessCoordinator.Assessment weak = coordinator.assess(pressure100,
                "Explain what this README says.", workspace);
        assertTrue(weak.decision().strategy() != ExecutionStrategy.EXPLORATORY);
        assertTrue(weak.explorationApproaches().isEmpty());
        assertFalse(weak.budget().stopReason().isBlank());
    }

    @Test
    void experienceFailuresDoNotInflateHistoricalOpportunityEvidence() throws Exception {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("exp-signal.db"));
        new SchemaMigrationService(db).migrate();
        SqliteExperienceService experience = new SqliteExperienceService(db);
        experience.record(new Experience("f1", Experience.FAILED_APPROACH, "k", "failed same task",
                "evidence", false, true, "s", Instant.now(), 0.5,
                Experience.EVALUATION, Experience.SCOPE_TASK, "", "PERFORMANCE",
                "", Experience.STATUS_ACTIVE, "", "h", 0, null));
        AdaptiveHarnessCoordinator coordinator =
                new AdaptiveHarnessCoordinator(() -> null, () -> experience);
        Session session = Session.builder().id("s-exp").title("t").workspaceId("w")
                .state(SessionState.CREATED).build();
        Workspace workspace = new Workspace("w", "w", WorkspaceMode.LOCAL,
                temp.toString(), List.of(), Instant.now());
        var assessment = coordinator.assess(session,
                "Optimize performance of the parser and compare at least two approaches.",
                workspace);
        var opp = assessment.opportunity();
        assertEquals(0.0, opp.historicalEvidence(), 0.0001);
        assertTrue(opp.reasons().stream().anyMatch(r -> r.contains("historicalFailures=1")),
                opp.reasons().toString());
    }

    private static final class ReasoningOnlyProvider implements LlmProvider {
        int calls;

        @Override public String providerId() { return "fake-reasoning"; }
        @Override public String displayName() { return "Reasoning Only"; }
        @Override public String baseUrl() { return "fake://reasoning"; }
        @Override public boolean isLocal() { return true; }
        @Override public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("reasoning-model", "Reasoning", "fake-reasoning",
                    8192, true));
        }
        @Override public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }
        @Override public ChatResponse complete(ChatRequest request) {
            calls++;
            return new ChatResponse("", "length", 54, 8, 1, false);
        }
    }

    @Test
    void reasoningOnlyEmptyResponseProducesActionableDiagnosticWithoutUnboundedRetries() {
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> { });
        InMemoryWorkspaceService workspaces = new InMemoryWorkspaceService(bus);
        InMemorySessionService sessions = new InMemorySessionService(bus, workspaces);
        Workspace ws = workspaces.createWorkspace("ws", WorkspaceMode.LOCAL, temp.toString());
        Session session = sessions.createSession(new SessionService.CreateSessionRequest(
                "reasoning", ws.id(), null, null, null, null));
        ReasoningOnlyProvider provider = new ReasoningOnlyProvider();
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers,
                new ToolEngine(registry, bus), registry, new ContextEngine(null), sessions);
        ToolCallingAgentLoop.Outcome outcome = loop.run(ws, session, "Do work",
                "fake-reasoning", "reasoning-model", new java.util.HashMap<>(), () -> false);
        assertFalse(outcome.success());
        assertTrue(outcome.summary().contains("finishReason=length"), outcome.summary());
        assertTrue(outcome.summary().contains("reasoningTokens=1"), outcome.summary());
        assertTrue(outcome.summary().contains("configure reasoning disabled/low"),
                outcome.summary());
        assertEquals(2, provider.calls, "must stop after bounded two attempts");
    }
}
