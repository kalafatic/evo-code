package eu.kalafatic.evocode.tests.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.ChangeSet;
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
import eu.kalafatic.evocode.harness.evolution.ArchitecturalProfileAnalyzer;
import eu.kalafatic.evocode.harness.evolution.CandidateDiversityAnalyzer;
import eu.kalafatic.evocode.harness.evolution.EvolutionEngine;
import eu.kalafatic.evocode.harness.intelligence.AdaptiveHarnessCoordinator;
import eu.kalafatic.evocode.harness.intelligence.ExplorationBudgetTracker;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.recovery.CandidateRecoveryService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Genuine multi-generation evolution: real parent/descendant lineage, inherited worktree
 * and evaluation knowledge, measurable improvement without hard-gate violation, evidence-
 * based selection, convergence, combination, architectural diversity, budget exhaustion,
 * cancellation, restart recovery and classification.
 */
class MultiGenerationEvolutionTest {

    @TempDir
    Path temp;

    private static final String PARENT_DOC =
            "# Execution Architecture Design\n"
            + "## Components and Responsibilities\n"
            + "SchedulerService owns scheduling and queue management. ExecutionEngine depends "
            + "on SchedulerService. WorkerAdapter communicates with ExecutionEngine. "
            + "SQLiteRepository persists state and leases in SQLite transactions.\n"
            + "## Execution Model and Persistence\n"
            + "Asynchronous worker queues use SQLite transactions and durable leases; state "
            + "ownership belongs to SchedulerService and SQLiteRepository.\n"
            + "## Failure Handling and Recovery\n"
            + "Retry recovery uses idempotent leases, timeout cancellation, checkpoint resume "
            + "and restart recovery.\n"
            + "## Extension Points and Interfaces\n"
            + "Extensible SPI handler policy registry and provider adapter define the API "
            + "contract event interface.\n"
            + "## Decisions and Trade-offs\n"
            + "Selected alternative A; rejected alternative B; mandatory constraint "
            + "compatibility; trade-off latency reliability complexity.\n"
            + "## Lifecycle Notes\n"
            + "Lifecycle ownership is only partially described; recovery detail is incomplete.\n";

    private static final String IMPROVED_DOC =
            "# Execution Architecture Design — Generation 2\n"
            + "## Components and Responsibilities\n"
            + "SchedulerService owns scheduling and queue management. ExecutionEngine depends "
            + "on SchedulerService. WorkerAdapter communicates with ExecutionEngine. "
            + "SQLiteRepository persists state and leases in SQLite transactions. "
            + "LifecycleManager owns lifecycle state transitions and recovery orchestration.\n"
            + "## Execution Model and Persistence\n"
            + "Asynchronous worker queues use SQLite transactions and durable leases; state "
            + "ownership belongs to SchedulerService and LifecycleManager.\n"
            + "## Failure Handling and Recovery\n"
            + "Retry recovery uses idempotent leases, timeout cancellation, checkpoint resume, "
            + "restart recovery and lifecycle transition validation.\n"
            + "## Extension Points and Interfaces\n"
            + "Extensible SPI handler policy registry and provider adapter define the API "
            + "contract event interface.\n"
            + "## Decisions and Trade-offs\n"
            + "Selected alternative A; rejected alternative B; mandatory constraint "
            + "compatibility; trade-off latency reliability complexity.\n"
            + "## Lifecycle Management\n"
            + "Lifecycle ownership is explicit: LifecycleManager validates state transitions, "
            + "persists lifecycle state in SQLiteRepository, recovers interrupted leases on "
            + "restart and releases resources on cancellation.\n";

    private static final String EQUIVALENT_DOC_DIFFERENT_WORDING =
            "# Execution Architecture Design\n"
            + "## Components and Responsibilities\n"
            + "SchedulerService is responsible for queue management and scheduling; "
            + "ExecutionEngine depends on SchedulerService; WorkerAdapter talks to "
            + "ExecutionEngine; SQLiteRepository persists leases and state in SQLite.\n"
            + "## Execution Model and Persistence\n"
            + "Asynchronous workers process queued work; state ownership is held by "
            + "SchedulerService; durable leases and SQLite transactions provide persistence.\n"
            + "## Failure Handling and Recovery\n"
            + "Recovery applies retry, idempotent lease expiry, timeout cancellation, "
            + "checkpoint resume and restart recovery.\n"
            + "## Extension Points and Interfaces\n"
            + "The extensible SPI registry, handler policy and provider adapter define the "
            + "event interface and API contract.\n"
            + "## Decisions and Trade-offs\n"
            + "Decision: selected alternative A, rejected alternative B, mandatory constraint "
            + "compatibility; trade-off latency reliability complexity.\n"
            + "## Lifecycle Notes\n"
            + "Lifecycle ownership is only partially described; recovery detail is incomplete.\n";

    private static final String ALTERNATIVE_FAILED_DOC =
            "# Alternative Design\n"
            + "WorkerQueue depends on QueueManager in SQLite. Selected alternative B with "
            + "trade-off simplicity.\n";

    private static final String DIFFERENT_ALTERNATIVE_DOC =
            "# Event Sourcing Design\n"
            + "## Components and Responsibilities\n"
            + "EventStore owns every state transition; CommandGateway depends on EventStore; "
            + "ReplayProjection subscribes to EventStore events; ProjectionRepository writes "
            + "read models in SQLite.\n"
            + "## Execution Model and Persistence\n"
            + "Event-sourced append-only journal with outbox projection; asynchronous batch "
            + "replay and snapshot persistence.\n"
            + "## Failure Handling and Recovery\n"
            + "Dead-letter replay, idempotent checkpoint recovery, quarantine and rollback.\n"
            + "## Decisions and Trade-offs\n"
            + "Selected option B instead of option A; trade-off complexity versus "
            + "scalability and recovery flexibility.\n";

    private record Fixture(JGitEngine git, Path root, Path repoDir, Workspace workspace,
                           SqliteDatabaseManager db, SqliteSessionService sessions,
                           SqliteWorkspaceService workspaces,
                           SqliteCandidateService candidates, EvolutionEngine engine,
                           FakeLlmProvider provider) {
        Session newSession() {
            var session = sessions.createSession(new SessionService.CreateSessionRequest(
                    "evo", workspace.id(), null, null, null, null));
            sessions.transition(session.getId(), SessionState.RUNNING);
            return session;
        }
    }

    private Fixture fixture(FakeLlmProvider provider) throws Exception {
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(
                temp.resolve("mg-" + UUID.randomUUID() + ".db"));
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
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel(provider.providerId(), "fake-model");
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine, registry,
                new ContextEngine(ops), sessions);
        SqliteCandidateService candidates = new SqliteCandidateService(db);
        EvolutionEngine engine = new EvolutionEngine(loop, new EvaluationEngine(providers, router),
                agentEngine, bus, () -> candidates, () -> sessions, () -> workspaces, git,
                temp.resolve("iso-" + UUID.randomUUID()));
        engine.setToolEngineSupplier(() -> toolEngine);
        return new Fixture(git, root, repoDir, workspace, db, sessions, workspaces,
                candidates, engine, provider);
    }

    private ExplorationBudget budget(int maxCandidates, int maxGenerations, int maxRequests,
                                     long maxTokens, long maxElapsed) {
        return new ExplorationBudget("budget-" + UUID.randomUUID(), "s", 100, maxCandidates,
                maxGenerations, 1, maxRequests, maxTokens, maxElapsed, 85, 0, 0,
                0, 0, 0, 0, 0, 0,
                ExplorationBudget.STATUS_ACTIVE, "", 1000L, 1000L);
    }

    private static String write(String path, String content) {
        return "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"" + path
                + "\",\"content\":\"" + content.replace("\\", "\\\\")
                        .replace("\"", "\\\"").replace("\n", "\\n") + "\"}}";
    }

    private static String eval(String verdict, String findings, String action) {
        return "{\"verdict\":\"" + verdict + "\",\"findings\":\"" + findings
                + "\",\"confidence\":\"high\",\"recommendedAction\":\"" + action + "\"}";
    }

    @Test
    void descendantInheritsParentWorkAndKnowledgeAndImprovesToSelection() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                write("docs/design.md", PARENT_DOC),
                write("src/InheritedDecision.txt", "PARENT_DECISION_KEEP"),
                "{\"final\":\"candidate 1 complete\"}",
                eval("PASS_WITH_LIMITATIONS", "minor limitation: lifecycle ownership unclear",
                        "Clarify lifecycle management ownership and recovery"),
                write("docs/design.md", ALTERNATIVE_FAILED_DOC),
                "{\"final\":\"candidate 2 complete\"}",
                eval("FAIL", "incomplete architecture lacking required components and recovery",
                        "expand design"),
                write("docs/design.md", IMPROVED_DOC),
                "{\"final\":\"generation 2 improved lifecycle management\"}",
                eval("PASS", "lifecycle ownership and recovery clarified; mandatory concepts present",
                        "none"));
        Fixture h = fixture(provider);
        Session session = h.newSession();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(3, 2, 40, 1_000_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine().evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Design a durable cross-component execution architecture with "
                                + "lifecycle management, recovery, interfaces and trade-offs.",
                        h.workspace(), h.repoDir(), List.of("modular scheduler design",
                                "event-driven worker design"),
                        "fake", "fake-model", AgentRole.MAIN, 3, 100,
                        tracker.initial(), tracker, () -> false));

        assertEquals(3, outcomes.size());
        assertEquals(2, tracker.usedGenerations());
        assertEquals(3, tracker.usedCandidates());
        ExplorationBudget snapshot = tracker.snapshot();
        assertEquals(ExplorationBudget.STATUS_COMPLETED, snapshot.status());
        assertEquals("SELECTED_CANDIDATE", snapshot.stopReason());

        // Persist through a fresh store instance (restart/reload durability).
        SqliteCandidateService reloaded = new SqliteCandidateService(h.db());
        List<Candidate> stored = reloaded.listBySession(session.getId());
        assertEquals(3, stored.size(), stored.toString());
        Map<Integer, List<Candidate>> byGeneration = new java.util.TreeMap<>();
        for (Candidate c : stored) {
            byGeneration.computeIfAbsent(c.generation(), k -> new ArrayList<>()).add(c);
        }
        assertEquals(2, byGeneration.get(1).size());
        assertEquals(1, byGeneration.get(2).size());
        Candidate child = byGeneration.get(2).get(0);
        Candidate parent1 = byGeneration.get(1).get(0);
        Candidate parent2 = byGeneration.get(1).get(1);

        // Real lineage persisted (parent id, parent array and full lineage history).
        assertEquals(Candidate.SELECTED, child.state());
        assertEquals(2, child.generation());
        List<String> childParents = parseIds(child.parentCandidateIdsJson());
        assertTrue(childParents.contains(parent1.id()), child.parentCandidateIdsJson());
        assertEquals(parent1.id(), child.parentCandidateId());
        assertEquals(2, parseLineage(child.lineageHistoryJson()).size());
        assertEquals("REFINEMENT", parseExperiment(child).path("mutationType").asText());
        assertTrue(child.genomeJson().contains("inheritedDecisions"), child.genomeJson());
        assertEquals(Candidate.SURVIVOR, parent1.state(), parent1.evaluation());
        assertEquals(Candidate.REJECTED, parent2.state());
        assertEquals("REJECTED", parent2.acceptanceStatus());

        // The descendant inherited the parent workspace, including files it did not touch.
        Path childWorktree = Path.of(child.worktreeRoot());
        assertEquals("PARENT_DECISION_KEEP",
                Files.readString(childWorktree.resolve("src/InheritedDecision.txt")).trim());
        String childDoc = Files.readString(childWorktree.resolve("docs/design.md"));
        assertTrue(childDoc.contains("LifecycleManager"), childDoc);
        // Parent worktree was not mutated by the descendant.
        assertFalse(Files.readString(Path.of(parent1.worktreeRoot())
                .resolve("docs/design.md")).contains("Generation 2"));

        // Evaluation knowledge reached the descendant prompt (not just workspace copy).
        List<String> allPrompts = new ArrayList<>();
        for (ChatRequest request : provider.requests()) {
            request.messages().forEach(m -> allPrompts.add(m.content()));
        }
        String combined = String.join("\n", allPrompts);
        assertTrue(combined.contains("EVOLUTIONARY DESCENDANT — generation 2"), combined);
        assertTrue(combined.contains("Parent candidate: " + parent1.id()), combined);
        assertTrue(combined.contains("PASS_WITH_LIMITATIONS"), combined);
        assertTrue(combined.contains("Clarify lifecycle management ownership and recovery"),
                combined);
        assertTrue(combined.contains("Inherited work: this candidate starts from the parent"),
                combined);

        // Fitness demonstrates measurable improvement over the parent.
        JsonNode childFitness = new ObjectMapper().readTree(child.fitnessJson());
        JsonNode parentFitness = new ObjectMapper().readTree(parent1.fitnessJson());
        assertTrue(childFitness.path("improvement").path("improved").asBoolean(),
                child.fitnessJson());
        assertEquals(parent1.id(), childFitness.path("improvement")
                .path("parentCandidateId").asText());
        assertTrue(childFitness.path("improvement").path("scoreDelta").asDouble() > 0.0,
                child.fitnessJson());
        assertTrue(parseImprovements(childFitness).contains("evaluationQuality"),
                child.fitnessJson());
        assertTrue(childFitness.path("score").asDouble()
                > parentFitness.path("score").asDouble());
        assertTrue(childFitness.path("architectureProfile").path("components").size() > 0,
                child.fitnessJson());
        assertTrue(childFitness.path("resourceConsumption").isMissingNode());
        JsonNode resources = new ObjectMapper().readTree(child.resourceConsumptionJson());
        assertTrue(resources.path("modelRequests").asInt() >= 3, child.resourceConsumptionJson());
        assertTrue(resources.path("totalTokens").asLong() > 0, child.resourceConsumptionJson());
        assertTrue(child.lineageHistoryJson().contains("PASS_WITH_LIMITATIONS"),
                child.lineageHistoryJson());
    }

    @Test
    void noImprovementDescendantConvergesAndKeepsVerifiedParent() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                write("docs/design.md", PARENT_DOC),
                "{\"final\":\"parent complete\"}",
                eval("PASS", "design accepted", "none"),
                write("docs/alternative.md", DIFFERENT_ALTERNATIVE_DOC),
                "{\"final\":\"alternative complete\"}",
                eval("PASS", "alternative accepted", "none"),
                write("docs/design.md", PARENT_DOC),
                "{\"final\":\"descendant produced the same design\"}",
                eval("PASS", "unused", "none"));
        Fixture h = fixture(provider);
        Session session = h.newSession();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(3, 2, 40, 1_000_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine().evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Design a durable execution architecture.",
                        h.workspace(), h.repoDir(), List.of("approach one", "approach two"),
                        "fake", "fake-model", AgentRole.MAIN, 3, 100,
                        tracker.initial(), tracker, () -> false));

        assertEquals(3, outcomes.size());
        ExplorationBudget snapshot = tracker.snapshot();
        assertEquals(ExplorationBudget.STATUS_COMPLETED, snapshot.status());
        assertEquals(ExplorationBudgetTracker.STOP_NO_IMPROVEMENT, snapshot.stopReason());
        Candidate child = outcomes.stream()
                .map(EvolutionEngine.CandidateOutcome::candidate)
                .filter(c -> c.generation() == 2).findFirst().orElseThrow();
        assertEquals(Candidate.REJECTED, child.state());
        assertEquals("NO_IMPROVEMENT", child.acceptanceStatus());
        assertTrue(child.evaluation().startsWith("NO_IMPROVEMENT"), child.evaluation());
        assertTrue(child.fitnessJson().contains("noImprovement"), child.fitnessJson());
        Candidate selected = outcomes.stream()
                .map(EvolutionEngine.CandidateOutcome::candidate)
                .filter(c -> Candidate.SELECTED.equals(c.state())).findFirst().orElseThrow();
        assertEquals(1, selected.generation());
    }

    @Test
    void inferiorDescendantIsRejectedAndBetterParentRemainsSelected() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                write("docs/design.md", PARENT_DOC),
                "{\"final\":\"parent complete\"}",
                eval("PASS", "design accepted", "none"),
                write("docs/alternative.md", ALTERNATIVE_FAILED_DOC),
                "{\"final\":\"alternative complete\"}",
                eval("FAIL", "incomplete architecture", "expand design"),
                write("docs/design.md", ALTERNATIVE_FAILED_DOC),
                "{\"final\":\"descendant regressed\"}",
                eval("FAIL", "descendant regressed and lost mandatory concepts",
                        "restore parent design"));
        Fixture h = fixture(provider);
        Session session = h.newSession();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(3, 2, 40, 1_000_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine().evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Design a durable execution architecture.",
                        h.workspace(), h.repoDir(), List.of("approach one", "approach two"),
                        "fake", "fake-model", AgentRole.MAIN, 3, 100,
                        tracker.initial(), tracker, () -> false));
        Candidate child = outcomes.stream()
                .map(EvolutionEngine.CandidateOutcome::candidate)
                .filter(c -> c.generation() == 2).findFirst().orElseThrow();
        assertEquals(Candidate.REJECTED, child.state());
        assertTrue(child.fitnessJson().contains("\"improved\":false"), child.fitnessJson());
        Candidate selected = outcomes.stream()
                .map(EvolutionEngine.CandidateOutcome::candidate)
                .filter(c -> Candidate.SELECTED.equals(c.state())).findFirst().orElseThrow();
        assertEquals(1, selected.generation());
        assertEquals(Candidate.SELECTED, selected.state());
        assertTrue(tracker.stopReason().equals(ExplorationBudgetTracker.STOP_NO_IMPROVEMENT),
                tracker.stopReason());
    }

    @Test
    void combinationDescendantUsesBothParentsAndPersistsTwoParentLineage() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                // Generation 1 candidate 1
                write("docs/a.md", PARENT_DOC),
                "{\"final\":\"candidate A\"}",
                eval("PASS_WITH_LIMITATIONS", "limitation A", "refine A"),
                // Generation 1 candidate 2
                write("docs/b.md", DIFFERENT_ALTERNATIVE_DOC),
                "{\"final\":\"candidate B\"}",
                eval("PASS_WITH_LIMITATIONS", "limitation B", "refine B"),
                // Generation 2 refinement of primary parent
                write("docs/a.md", IMPROVED_DOC),
                "{\"final\":\"refinement improved A\"}",
                eval("PASS", "refinement resolved limitation A", "none"),
                // Generation 2 combination of primary and secondary parents
                write("docs/combined.md", IMPROVED_DOC),
                "{\"final\":\"combined A and B\"}",
                eval("PASS", "combined design resolved limitations", "none"));
        Fixture h = fixture(provider);
        Session session = h.newSession();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(4, 2, 60, 1_000_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine().evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Design a durable execution architecture.",
                        h.workspace(), h.repoDir(), List.of("modular design", "event design"),
                        "fake", "fake-model", AgentRole.MAIN, 4, 100,
                        tracker.initial(), tracker, () -> false));

        assertEquals(4, outcomes.size());
        assertEquals(2, tracker.usedGenerations());
        assertEquals(4, tracker.usedCandidates());
        List<Candidate> generation2 = outcomes.stream()
                .map(EvolutionEngine.CandidateOutcome::candidate)
                .filter(c -> c.generation() == 2).toList();
        assertEquals(2, generation2.size());
        Candidate combination = generation2.stream()
                .filter(c -> parseExperiment(c).path("mutationType").asText()
                        .equals("COMBINATION"))
                .findFirst().orElseThrow();
        List<String> parents = parseIds(combination.parentCandidateIdsJson());
        assertEquals(2, parents.size(), combination.parentCandidateIdsJson());
        assertEquals("COMBINATION", parseExperiment(combination)
                .path("mutationType").asText());
        assertTrue(combination.evaluation().contains("[selection: selected candidate ")
                || Candidate.SELECTED.equals(combination.state())
                || Candidate.SURVIVOR.equals(combination.state()), combination.evaluation());
        // The secondary parent workspace path and knowledge were provided to the combining agent.
        String combined = provider.requests().stream()
                .flatMap(r -> r.messages().stream())
                .map(m -> m.content())
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(combined.contains("Secondary parent candidate: " + parents.get(1)),
                combined);
        assertTrue(combined.contains("combination") || combined.contains("Combine compatible"),
                combined);
        // Combined candidate inherited the primary parent's workspace artifacts.
        assertTrue(Files.exists(Path.of(combination.worktreeRoot()).resolve("docs/a.md"))
                || Files.exists(Path.of(combination.worktreeRoot()).resolve("docs/combined.md")));
    }

    @Test
    void architecturalDiversityRecognizesEquivalentAndDifferentArchitectures() throws Exception {
        Workspace ws = new Workspace("w", "w", WorkspaceMode.LOCAL, temp.toString(),
                List.of(), Instant.now());
        CandidateDiversityAnalyzer.Snapshot first = snapshot(ws, "docs/design.md", PARENT_DOC);
        CandidateDiversityAnalyzer.Snapshot equivalent = snapshot(ws, "docs/design.md",
                EQUIVALENT_DOC_DIFFERENT_WORDING);
        CandidateDiversityAnalyzer.Snapshot different = snapshot(ws, "docs/design.md",
                DIFFERENT_ALTERNATIVE_DOC);
        ArchitecturalProfileAnalyzer.Profile p1 = ArchitecturalProfileAnalyzer.analyze(first);
        ArchitecturalProfileAnalyzer.Profile p2 = ArchitecturalProfileAnalyzer
                .analyze(equivalent);
        ArchitecturalProfileAnalyzer.Profile p3 = ArchitecturalProfileAnalyzer
                .analyze(different);
        assertTrue(ArchitecturalProfileAnalyzer.equivalentArchitecture(p1, p2),
                "same architecture described with different wording must be equivalent: "
                        + ArchitecturalProfileAnalyzer.overallSimilarity(p1, p2));
        assertFalse(ArchitecturalProfileAnalyzer.equivalentArchitecture(p1, p3),
                "different component/dependency architecture must be materially distinct");
        assertTrue(ArchitecturalProfileAnalyzer.componentSimilarity(p1, p3) < 0.6,
                ArchitecturalProfileAnalyzer.componentSimilarity(p1, p3)
                        + " " + p1.terms("components") + " vs " + p3.terms("components"));
        assertTrue(ArchitecturalProfileAnalyzer.overallSimilarity(p1, p2)
                > ArchitecturalProfileAnalyzer.overallSimilarity(p1, p3));
    }

    @Test
    void engineRejectsEquivalentArchitectureDuplicateBeforeEvaluation() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                write("docs/design.md", PARENT_DOC),
                "{\"final\":\"candidate 1 complete\"}",
                eval("PASS", "design accepted", "none"),
                write("docs/design.md", EQUIVALENT_DOC_DIFFERENT_WORDING),
                "{\"final\":\"candidate 2 complete\"}");
        Fixture h = fixture(provider);
        Session session = h.newSession();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(2, 1, 20, 500_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine().evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Design a durable execution architecture.",
                        h.workspace(), h.repoDir(), List.of("approach one", "approach two"),
                        "fake", "fake-model", AgentRole.MAIN, 2, 50,
                        tracker.initial(), tracker, () -> false));
        assertEquals(2, outcomes.size());
        Candidate duplicate = outcomes.stream()
                .map(EvolutionEngine.CandidateOutcome::candidate)
                .filter(c -> "REJECTED_DUPLICATE".equals(c.acceptanceStatus()))
                .findFirst().orElseThrow();
        assertTrue(duplicate.evaluation().contains("equivalent architectural profile"),
                duplicate.evaluation());
        assertEquals("DUPLICATE_CANDIDATE_NO_ADDITIONAL_VALUE", tracker.stopReason());
        assertTrue(outcomes.stream().map(EvolutionEngine.CandidateOutcome::candidate)
                .anyMatch(c -> Candidate.SELECTED.equals(c.state())));
    }

    @Test
    void budgetExhaustionBeforeGenerationTwoIsNotConvergence() throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                write("docs/design.md", PARENT_DOC),
                "{\"final\":\"candidate 1 complete\"}",
                eval("PASS", "design accepted", "none"),
                write("docs/design.md", DIFFERENT_ALTERNATIVE_DOC),
                "{\"final\":\"candidate 2 complete\"}",
                eval("PASS", "unused", "none"));
        Fixture h = fixture(provider);
        Session session = h.newSession();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(3, 2, 3, 500_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine().evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Design a durable execution architecture.",
                        h.workspace(), h.repoDir(), List.of("approach one", "approach two"),
                        "fake", "fake-model", AgentRole.MAIN, 3, 100,
                        tracker.initial(), tracker, () -> false));
        ExplorationBudget snapshot = tracker.snapshot();
        assertEquals(ExplorationBudget.STATUS_EXHAUSTED, snapshot.status());
        assertEquals(ExplorationBudgetTracker.STOP_MODEL_REQUESTS, snapshot.stopReason());
        assertFalse(ExplorationBudgetTracker.STOP_NO_IMPROVEMENT.equals(snapshot.stopReason()));
        assertEquals(1, tracker.usedGenerations(),
                "generation 2 must not be claimed when the budget stopped exploration");
        assertTrue(outcomes.size() <= 2);
        // The budget exhaustion path must not create a converged evolutionary result.
        assertTrue(outcomes.stream().map(EvolutionEngine.CandidateOutcome::candidate)
                .anyMatch(c -> Candidate.BUDGET_EXHAUSTED.equals(c.state())
                        || Candidate.SELECTED.equals(c.state())), outcomes.toString());
    }

    @Test
    void cancellationMarksCandidateInterruptedAndDoesNotSelectWinner() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        FakeLlmProvider provider = new FakeLlmProvider(
                write("docs/design.md", PARENT_DOC),
                "{\"final\":\"should not be used\"}") {
            @Override
            public ChatResponse complete(ChatRequest request) {
                ChatResponse response = super.complete(request);
                cancelled.set(true);
                return response;
            }
        };
        Fixture h = fixture(provider);
        Session session = h.newSession();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(3, 2, 40, 1_000_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine().evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Design a durable execution architecture.",
                        h.workspace(), h.repoDir(), List.of("approach one", "approach two"),
                        "fake", "fake-model", AgentRole.MAIN, 3, 100,
                        tracker.initial(), tracker, cancelled::get));
        ExplorationBudget snapshot = tracker.snapshot();
        assertEquals(ExplorationBudget.STATUS_CANCELLED, snapshot.status());
        assertEquals("CANCELLED", snapshot.stopReason());
        assertEquals(1, outcomes.size());
        Candidate candidate = outcomes.get(0).candidate();
        assertEquals(Candidate.INTERRUPTED, candidate.state());
        assertEquals("CANCELLED", candidate.acceptanceStatus());
        assertTrue(outcomes.stream().map(EvolutionEngine.CandidateOutcome::candidate)
                .noneMatch(c -> Candidate.SELECTED.equals(c.state())));
        assertTrue(provider.requests().size() <= 1,
                "cancellation must stop further model requests: " + provider.requests().size());
    }

    @Test
    void classificationHandlesArchitectureBenchmarkAndPerformanceIntents() {
        String taskD = "Design a system architecture for a complex cross-component engineering "
                + "capability: durable, concurrent, recoverable long-running task orchestration "
                + "with independent verification and a secure tool execution boundary, "
                + "integrated into an existing modular OSGi Java application using SQLite. "
                + "Evaluate at least two materially different architectural approaches. "
                + "Efficiency constraint for the benchmark: write the complete document in one "
                + "write_file call and finish immediately after the short summary.";
        String taskF = "Make and justify an architecture decision for a new scalable, durable, "
                + "multi-tenant task-execution capability inside an existing modular Java "
                + "OSGi/SQLite platform. Compare at least three architectural alternatives on "
                + "concrete trade-offs, select one, document rejected alternatives and why.";
        String perf = "Optimize performance of the Greeter implementation and compare at least "
                + "two approaches.";
        String bugfix = "Work only inside this Java Maven project. Fix sumInclusive so it sums "
                + "the range from start through end inclusive.";
        assertEquals("ARCHITECTURE", AdaptiveHarnessCoordinator.classifyTask(taskD));
        assertEquals("ARCHITECTURE", AdaptiveHarnessCoordinator.classifyTask(taskF));
        assertEquals("PERFORMANCE", AdaptiveHarnessCoordinator.classifyTask(perf));
        assertEquals("BUGFIX", AdaptiveHarnessCoordinator.classifyTask(bugfix));

        AdaptiveHarnessCoordinator coordinator =
                new AdaptiveHarnessCoordinator(() -> null, () -> null);
        Session session = Session.builder().id("s-arch").title("t").workspaceId("w")
                .state(SessionState.CREATED).metadata(Map.of(
                        AdaptiveHarnessCoordinator.PRESSURE_KEY, "100")).build();
        Workspace ws = new Workspace("w", "w", WorkspaceMode.LOCAL, temp.toString(),
                List.of(), Instant.now());
        AdaptiveHarnessCoordinator.Assessment assessment = coordinator.assess(session, taskD, ws);
        assertEquals("ARCHITECTURE", assessment.decision().taskClass());
        assertEquals(ExecutionStrategy.EXPLORATORY, assessment.decision().strategy());
        assertEquals(2, assessment.budget().maxGenerations(),
                "high pressure must allow a second generation");
        assertTrue(assessment.budget().maxCandidates() >= 3);
    }

    @Test
    void interruptedLineageSurvivesRestartRecoveryUnmodified() throws Exception {
        Fixture h = fixture(new FakeLlmProvider("{\"final\":\"unused\"}"));
        Session session = h.newSession();
        String parentId = "parent-1";
        String childId = "child-2";
        Instant now = Instant.now();
        h.candidates().record(new Candidate(parentId, session.getId(), "p", 1, null, null,
                "Parent", "approach one", temp.resolve("p").toString(),
                Candidate.REJECTED, "FAIL: incomplete", now, now, "ref-1",
                "{\"generation\":1,\"approach\":\"approach one\"}", "[]", 1,
                "{\"maxGenerations\":2}", "{\"modelRequests\":3}",
                "{\"score\":0.4}", "REJECTED", "[{\"generation\":1}]"));
        h.candidates().record(new Candidate(childId, session.getId(), "p", 1, parentId,
                null, "Child", "refine", temp.resolve("c").toString(),
                Candidate.IMPLEMENTING, null, now, now, "ref-1",
                "{\"generation\":2,\"approach\":\"refine\",\"parentIds\":[\""
                        + parentId + "\"]}",
                "[\"" + parentId + "\"]", 2, "{\"maxGenerations\":2,\"mutationType\":"
                        + "\"REFINEMENT\"}", "{}", "{}", "PENDING",
                "[{\"generation\":1,\"candidateId\":\"parent-1\"},"
                        + "{\"generation\":2,\"candidateId\":\"child-2\","
                        + "\"parentIds\":[\"parent-1\"]}]"));

        int reconciled = new CandidateRecoveryService(h.sessions(), h.workspaces(),
                new SqliteCandidateService(h.db())).recover();
        assertEquals(1, reconciled);
        Candidate recovered = new SqliteCandidateService(h.db()).get(childId).orElseThrow();
        assertEquals(Candidate.INTERRUPTED, recovered.state());
        assertEquals(2, recovered.generation());
        assertEquals(parentId, recovered.parentCandidateId());
        assertEquals("[\"" + parentId + "\"]", recovered.parentCandidateIdsJson());
        assertEquals(2, parseLineage(recovered.lineageHistoryJson()).size());
        assertEquals("REFINEMENT", parseExperiment(recovered).path("mutationType").asText());
        Candidate parent = new SqliteCandidateService(h.db()).get(parentId).orElseThrow();
        assertEquals(Candidate.REJECTED, parent.state());
    }

    @Test
    void alternateBranchIsCreatedAlongsideRefinementWhenBudgetAllowsTwoDescendants()
            throws Exception {
        FakeLlmProvider provider = new FakeLlmProvider(
                write("docs/design.md", PARENT_DOC),
                "{\"final\":\"parent complete\"}",
                eval("PASS_WITH_LIMITATIONS", "minor limitation", "resolve limitation"),
                write("docs/design.md", IMPROVED_DOC),
                "{\"final\":\"refined parent\"}",
                eval("PASS", "limitation resolved", "none"),
                write("docs/alternate.md", DIFFERENT_ALTERNATIVE_DOC),
                "{\"final\":\"alternate architecture branch\"}",
                eval("PASS", "alternate branch accepted", "none"));
        Fixture h = fixture(provider);
        Session session = h.newSession();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(3, 2, 40, 1_000_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine().evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Design a durable execution architecture.",
                        h.workspace(), h.repoDir(), List.of("single initial approach"),
                        "fake", "fake-model", AgentRole.MAIN, 3, 100,
                        tracker.initial(), tracker, () -> false));
        assertEquals(3, outcomes.size());
        assertEquals(2, tracker.usedGenerations());
        List<Candidate> gen2 = outcomes.stream()
                .map(EvolutionEngine.CandidateOutcome::candidate)
                .filter(c -> c.generation() == 2).toList();
        assertEquals(2, gen2.size());
        assertTrue(gen2.stream().anyMatch(c -> "REFINEMENT".equals(
                parseExperiment(c).path("mutationType").asText())));
        Candidate alternate = gen2.stream()
                .filter(c -> "ALTERNATE_BRANCH".equals(
                        parseExperiment(c).path("mutationType").asText()))
                .findFirst().orElseThrow();
        assertEquals(1, parseIds(alternate.parentCandidateIdsJson()).size());
        assertTrue(alternate.genomeJson().contains("Explore a materially different"),
                alternate.genomeJson());
    }

    @Test
    void modelFailureIsReportedDistinctlyAndDoesNotClaimConvergence() throws Exception {
        Fixture h = fixture(FakeLlmProvider.throwing());
        Session session = h.newSession();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(
                budget(1, 1, 10, 100_000L, 600L));
        List<EvolutionEngine.CandidateOutcome> outcomes = h.engine().evolve(
                new EvolutionEngine.EvolutionRequest(session.getId(), null,
                        "Design a durable execution architecture.",
                        h.workspace(), h.repoDir(), List.of("approach one"),
                        "fake", "fake-model", AgentRole.MAIN, 1, 100,
                        tracker.initial(), tracker, () -> false));
        assertEquals(1, outcomes.size());
        assertTrue(outcomes.stream().map(EvolutionEngine.CandidateOutcome::candidate)
                .noneMatch(c -> Candidate.SELECTED.equals(c.state())));
        assertEquals(ExplorationBudgetTracker.STOP_MODEL_FAILURE, tracker.stopReason());
        assertFalse(ExplorationBudgetTracker.STOP_NO_IMPROVEMENT.equals(tracker.stopReason()));
    }

    private CandidateDiversityAnalyzer.Snapshot snapshot(Workspace ws, String path,
                                                         String content) throws Exception {
        Path target = Path.of(ws.rootPath()).resolve(path);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
        ChangeSet cs = new ChangeSet("cs", "s", "r", "change", List.of(
                new FileChange(path, null, FileChangeStatus.ADDED, List.of())), Instant.now());
        return CandidateDiversityAnalyzer.snapshot(ws, List.of(cs));
    }

    private static List<String> parseIds(String json) throws Exception {
        List<String> ids = new ArrayList<>();
        JsonNode node = new ObjectMapper().readTree(json);
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                ids.add(item.asText());
            }
        }
        return ids;
    }

    private static JsonNode parseLineage(String json) throws Exception {
        return new ObjectMapper().readTree(json);
    }

    private static JsonNode parseExperiment(Candidate candidate) {
        try {
            return new ObjectMapper().readTree(candidate.experimentConfigJson());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> parseImprovements(JsonNode fitness) {
        List<String> dims = new ArrayList<>();
        for (JsonNode item : fitness.path("improvement").path("dimensions")) {
            dims.add(item.asText());
        }
        return dims;
    }
}
