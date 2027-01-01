package eu.kalafatic.evocode.tests.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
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
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteAdaptiveIntelligenceService;
import eu.kalafatic.evocode.persistence.service.SqliteCandidateService;
import eu.kalafatic.evocode.persistence.service.SqliteExperienceService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Evolution Pressure benchmark matrix (0 / 25 / 50 / 75 / 100) over the real unified
 * SessionExecutor/AdaptiveHarnessCoordinator/EvolutionEngine runtime with deterministic
 * scripted providers and independent evaluation. Verifies that pressure 0 preserves the
 * direct path with zero candidate work, that intermediate pressures are opportunity-gated
 * and bounded, and that pressure 100 still respects the explicit exploration budget.
 *
 * <p>The JSON result is written to {@code target/adaptive-pressure-benchmark.json} for the
 * timestamped benchmark evidence/report pipeline; it never touches prior benchmark dirs.</p>
 */
class AdaptivePressureBenchmarkTest {

    @TempDir
    Path temp;

    private record Run(int pressure, String strategy, String taskClass, double opportunityScore,
                       String budgetStatus, String stopReason, int maxCandidates,
                       int usedCandidates, int candidateCount, int providerRequests,
                       long elapsedMs, boolean accepted) {
    }

    private Run runAtPressure(int pressure) throws Exception {
        int expectedCandidates = pressure >= 100 ? 3 : pressure >= 50 ? 2 : 0;
        List<String> responses = new ArrayList<>();
        if (expectedCandidates == 0) {
            responses.add("{\"tool\":\"write_file\",\"arguments\":{\"path\":\"project/src/Greeter.java\","
                    + "\"content\":\"public class Greeter { public String greet() { return \\\"Hi\\\"; } }\"}}");
            responses.add("{\"final\":\"Implemented greet().\"}");
            responses.add("{\"verdict\":\"PASS\",\"findings\":\"verified\",\"confidence\":\"high\","
                    + "\"recommendedAction\":\"none\"}");
        } else {
            for (int i = 1; i <= expectedCandidates; i++) {
                responses.add("{\"tool\":\"write_file\",\"arguments\":{\"path\":\"src/Greeter.java\","
                        + "\"content\":\"public class Greeter { public String m" + i
                        + "() { return \\\"V" + i + "\\\"; } }\"}}");
                responses.add("{\"final\":\"candidate " + i + " implemented m" + i + "()\"}");
                // Generation 1 candidates pass with explicit limitations; the generation 2
                // descendant resolves them (PASS) so genuine progression is exercised at P100.
                boolean finalGeneration = i == 3;
                responses.add("{\"verdict\":\""
                        + (finalGeneration ? "PASS" : "PASS_WITH_LIMITATIONS")
                        + "\",\"findings\":\"candidate " + i
                        + (finalGeneration ? " verified with limitations resolved"
                                : " verified with minor limitations")
                        + "\",\"confidence\":\"high\",\"recommendedAction\":\""
                        + (finalGeneration ? "none" : "resolve remaining limitations")
                        + "\"}");
            }
            responses.add("{\"verdict\":\"PASS\",\"findings\":\"integrated result verified\","
                    + "\"confidence\":\"high\",\"recommendedAction\":\"none\"}");
        }

        Path root = temp.resolve("ws-" + pressure);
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("b"
                + pressure + "-" + UUID.randomUUID() + ".db"));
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

        FakeLlmProvider provider = new FakeLlmProvider(
                responses.toArray(new String[0]));
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        SqliteAdaptiveIntelligenceService intelligence =
                new SqliteAdaptiveIntelligenceService(db);
        SqliteCandidateService candidates = new SqliteCandidateService(db);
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
        EvolutionEngine evolution = new EvolutionEngine(loop,
                new EvaluationEngine(providers, router), agentEngine, bus,
                () -> candidates, () -> sessions, () -> workspaces, git,
                temp.resolve("iso-" + pressure + "-" + UUID.randomUUID()));
        evolution.setToolEngineSupplier(() -> toolEngine);
        executor.setEvolutionSupplier(() -> evolution);

        Session session = sessions.createSession(new SessionService.CreateSessionRequest(
                "pressure-" + pressure, workspace.id(), null, null, null, null));
        if (pressure > 0) {
            sessions.updateMetadata(session.getId(), java.util.Map.of(
                    "evolution.pressure", String.valueOf(pressure)));
        }
        long started = System.currentTimeMillis();
        executor.submit(session.getId(),
                "Optimize performance of the Greeter implementation and compare at least "
                        + "two approaches.");
        SessionState state = SessionState.CREATED;
        for (int i = 0; i < 400; i++) {
            state = sessions.getSession(session.getId()).orElseThrow().getState();
            if (state.isTerminal() || state == SessionState.WAITING_FOR_APPROVAL) {
                break;
            }
            Thread.sleep(25);
        }
        long elapsed = System.currentTimeMillis() - started;
        assertEquals(SessionState.WAITING_FOR_APPROVAL, state,
                "pressure " + pressure + " session failed: "
                        + sessions.listMessages(session.getId()));

        var decisions = intelligence.strategyDecisions(session.getId());
        var latest = decisions.get(decisions.size() - 1);
        var budget = intelligence.latestBudget(session.getId()).orElseThrow();
        int candidateCount = candidates.listBySession(session.getId()).size();
        if (pressure == 0) {
            assertEquals(0, candidateCount);
            assertTrue(latest.strategy() != ExecutionStrategy.EXPLORATORY,
                    "pressure 0 must preserve the standard path");
            assertEquals(0, latest.evolutionPressure());
            assertEquals("PRESSURE_ZERO", budget.stopReason());
            assertEquals(3, provider.requests().size());
        } else if (pressure == 25) {
            assertEquals(0, candidateCount);
            assertTrue(latest.strategy() != ExecutionStrategy.EXPLORATORY);
            assertFalse(budget.stopReason().isBlank());
        } else {
            assertEquals(expectedCandidates, candidateCount);
            assertEquals(ExecutionStrategy.EXPLORATORY, latest.strategy());
            assertEquals("SELECTED_CANDIDATE", budget.stopReason());
            assertEquals(expectedCandidates, budget.usedCandidates());
        }
        String baseline = Files.readString(repoDir.resolve("src/Greeter.java"));
        assertTrue(baseline.contains("greet()") || baseline.contains("m1()")
                || baseline.contains("m2()") || baseline.contains("m3()"), baseline);
        return new Run(pressure, latest.strategy().name(), latest.taskClass(),
                latest.opportunityScore(), budget.status(), budget.stopReason(),
                budget.maxCandidates(), budget.usedCandidates(), candidateCount,
                provider.requests().size(), elapsed, true);
    }

    @Test
    void pressureMatrixZeroThroughOneHundredIsBoundedAndVerified() throws Exception {
        List<Run> runs = new ArrayList<>();
        for (int pressure : new int[]{0, 25, 50, 75, 100}) {
            runs.add(runAtPressure(pressure));
        }
        assertEquals(0, runs.get(0).candidateCount());
        assertEquals(0, runs.get(1).candidateCount());
        assertEquals(2, runs.get(2).candidateCount());
        assertEquals(2, runs.get(3).candidateCount());
        assertEquals(3, runs.get(4).candidateCount());
        assertTrue(runs.get(4).maxCandidates() == 3);

        ObjectMapper mapper = new ObjectMapper();
        ObjectNode root = mapper.createObjectNode();
        root.put("generatedAtEpochMs", System.currentTimeMillis());
        root.put("taskClass", "PERFORMANCE");
        root.put("task", "Optimize performance of the Greeter implementation and compare "
                + "at least two approaches.");
        root.put("provider", "deterministic-scripted-fake");
        root.put("historicalBaseline", "EVO-Code Direct 97.3 weighted / 5/5 bugfix accepted "
                + "/ median 232.1s (Qwen3.8 Ollama, qwen38-multibackend-eto)");
        root.put("note", "Deterministic harness-level pressure matrix; not a live LLM run. "
                + "Prior live benchmark evidence was not modified.");
        ArrayNode rows = root.putArray("pressures");
        for (Run run : runs) {
            ObjectNode node = rows.addObject();
            node.put("pressure", run.pressure());
            node.put("strategy", run.strategy());
            node.put("taskClass", run.taskClass());
            node.put("opportunityScore", run.opportunityScore());
            node.put("budgetStatus", run.budgetStatus());
            node.put("stopReason", run.stopReason());
            node.put("maxCandidates", run.maxCandidates());
            node.put("usedCandidates", run.usedCandidates());
            node.put("candidateCount", run.candidateCount());
            node.put("providerRequests", run.providerRequests());
            node.put("elapsedMs", run.elapsedMs());
            node.put("accepted", run.accepted());
        }
        String configured = System.getProperty("evo.benchmark.out");
        Path out = configured == null || configured.isBlank()
                ? Path.of("target/adaptive-pressure-benchmark.json") : Path.of(configured);
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root));
    }
}
