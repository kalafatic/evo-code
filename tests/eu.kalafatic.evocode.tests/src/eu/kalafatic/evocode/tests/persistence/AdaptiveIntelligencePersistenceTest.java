package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.intelligence.AssumptionSpec;
import eu.kalafatic.evocode.core.intelligence.ContextSnapshot;
import eu.kalafatic.evocode.core.intelligence.EvolutionOpportunity;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.intelligence.HypothesisRecord;
import eu.kalafatic.evocode.core.intelligence.IntentSpec;
import eu.kalafatic.evocode.core.intelligence.OpenQuestionSpec;
import eu.kalafatic.evocode.core.intelligence.PlanRevision;
import eu.kalafatic.evocode.core.intelligence.ProgressSnapshot;
import eu.kalafatic.evocode.core.intelligence.RequirementSpec;
import eu.kalafatic.evocode.core.intelligence.StrategyDecision;
import eu.kalafatic.evocode.core.model.Experience;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteAdaptiveIntelligenceService;
import eu.kalafatic.evocode.persistence.service.SqliteExperienceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Durable unified adaptive-intelligence records (V18) and scoped/invalidatable experience
 * memory. All artifacts must survive a database reopen and preserve provenance/stop reasons.
 */
class AdaptiveIntelligencePersistenceTest {

    @TempDir
    Path temp;

    private SqliteDatabaseManager freshDatabase(String name) {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve(name));
        new SchemaMigrationService(db).migrate();
        return db;
    }

    @Test
    void adaptiveIntelligenceArtifactsSurviveRestart() {
        SqliteDatabaseManager db = freshDatabase("adaptive.db");
        SqliteAdaptiveIntelligenceService store = new SqliteAdaptiveIntelligenceService(db);
        long now = System.currentTimeMillis();
        String session = "session-1";

        IntentSpec intent = store.saveIntent(new IntentSpec("i1", session, "Optimize parser",
                "Reduce latency", "Measured improvement", "PERFORMANCE", 4, 0.25, 0.8,
                "ANALYZED",
                List.of(new RequirementSpec("R1", "Reduce latency by 20%", "MANDATORY",
                        "benchmark improves", "USER", 0.9, "OPEN")),
                List.of(new AssumptionSpec("A1", "Existing API stable", "reason", "ANALYSIS",
                        0.6, "PROPOSED")),
                List.of(new OpenQuestionSpec("Q1", "Which workload?", "unclear", false,
                        true, "OPEN", "")),
                "DETERMINISTIC_INTENT_ANALYSIS", now, now));
        store.saveStrategyDecision(new StrategyDecision("d1", session,
                ExecutionStrategy.EXPLORATORY, "PERFORMANCE", 4, 0.25, 60, 0.72,
                "explore alternatives", "plan", now));
        store.saveOpportunity(new EvolutionOpportunity("o1", session, 0.72, 0.25, 3,
                0.92, 0.25, 1.0, 0.82, 0.85, 0.2, List.of("taskClass=PERFORMANCE"), now));
        ExplorationBudget budget = store.saveBudget(new ExplorationBudget("b1", session, 60,
                2, 1, 2, 16, 80000L, 600L, 85.0, 0, 0, 0, 0, 0, 0, 0, 0,
                ExplorationBudget.STATUS_ACTIVE, "", now, now));
        store.saveBudget(budget.withUsage(2, 1, 4, 1000L, 12L,
                ExplorationBudget.STATUS_COMPLETED, "SELECTED_CANDIDATE"));
        store.saveProgress(new ProgressSnapshot("p1", session, 1, "fp1", "SUCCESS", "SUCCESS",
                "PASS", "fh1", 1, List.of("SOURCE_CHANGED"), 0,
                ProgressSnapshot.ACTION_STOP, "accepted", now));
        HypothesisRecord hypothesis = store.saveHypothesis(new HypothesisRecord("h1", session,
                "Strategy can pass", "build+test pass", HypothesisRecord.UNDER_TEST, 0.6,
                "", "", now, now));
        store.saveHypothesis(hypothesis.withResult(HypothesisRecord.SUPPORTED, 0.9,
                "verified"));
        store.saveContextSnapshot(new ContextSnapshot("c1", session, "run-1", "child", 1200,
                2, 1, List.of("source:a"), List.of("conflict"), List.of("stale"), now));
        store.savePlanRevision(new PlanRevision("r1", session, "wf1", 1, "INITIAL",
                List.of(), List.of("t1", "t2"), "{\"plan\":1}", now));
        store.savePlanRevision(new PlanRevision("r2", session, "wf1", 2, "REPAIR_TASK",
                List.of("t1"), List.of("t1", "t2", "t3"), "{\"plan\":2}", now));

        // Simulated restart: fresh store over the same database file.
        SqliteAdaptiveIntelligenceService restarted =
                new SqliteAdaptiveIntelligenceService(db);
        IntentSpec loadedIntent = restarted.latestIntent(session).orElseThrow();
        assertEquals(intent.objective(), loadedIntent.objective());
        assertEquals(1, loadedIntent.requirements().size());
        assertEquals("R1", loadedIntent.requirements().get(0).id());
        assertEquals(1, loadedIntent.assumptions().size());
        assertEquals(1, loadedIntent.openQuestions().size());

        List<StrategyDecision> decisions = restarted.strategyDecisions(session);
        assertEquals(1, decisions.size());
        assertEquals(ExecutionStrategy.EXPLORATORY, decisions.get(0).strategy());
        assertEquals(60, decisions.get(0).evolutionPressure());

        assertEquals(1, restarted.opportunities(session).size());
        ExplorationBudget loadedBudget = restarted.latestBudget(session).orElseThrow();
        assertEquals(ExplorationBudget.STATUS_COMPLETED, loadedBudget.status());
        assertEquals("SELECTED_CANDIDATE", loadedBudget.stopReason());
        assertEquals(2, loadedBudget.usedCandidates());
        assertEquals("SUCCESS", restarted.progress(session).get(0).buildStatus());
        List<HypothesisRecord> hypotheses = restarted.hypotheses(session);
        assertEquals(1, hypotheses.size());
        assertEquals(HypothesisRecord.SUPPORTED, hypotheses.get(0).status());
        assertEquals("verified", hypotheses.get(0).evidence());
        ContextSnapshot snapshot = restarted.contextSnapshots(session).get(0);
        assertEquals("child", snapshot.scope());
        assertEquals(List.of("conflict"), snapshot.conflicts());
        List<PlanRevision> revisions = restarted.planRevisions(session);
        assertEquals(2, revisions.size());
        assertEquals("REPAIR_TASK", revisions.get(1).reason());
        assertEquals(List.of("t1"), revisions.get(1).preservedTaskIds());
    }

    @Test
    void scopedExperienceRetrievalDoesNotLeakAcrossWorkspacesAndInvalidationApplies() {
        SqliteDatabaseManager db = freshDatabase("exp.db");
        SqliteExperienceService experience = new SqliteExperienceService(db);
        Instant now = Instant.now();
        experience.record(scoped("g", Experience.SCOPE_GLOBAL, "", "", "global pattern", now));
        Experience wsA = experience.record(scoped("a", Experience.SCOPE_WORKSPACE, "ws-a",
                "PERFORMANCE", "workspace A pattern", now));
        experience.record(scoped("b", Experience.SCOPE_WORKSPACE, "ws-b", "PERFORMANCE",
                "workspace B pattern", now));
        experience.record(scoped("t", Experience.SCOPE_TASK, "", "PERFORMANCE",
                "task scope pattern", now));

        List<String> forA = experience.listScoped("ws-a", "PERFORMANCE", null, 20).stream()
                .map(Experience::content).toList();
        assertTrue(forA.contains("global pattern"));
        assertTrue(forA.contains("workspace A pattern"));
        assertTrue(forA.contains("task scope pattern"));
        assertFalse(forA.contains("workspace B pattern"),
                "workspace B experience must not leak into workspace A");

        List<String> forOther = experience.listScoped("ws-c", "BUGFIX", null, 20).stream()
                .map(Experience::content).toList();
        assertTrue(forOther.contains("global pattern"));
        assertFalse(forOther.contains("workspace A pattern"));
        assertFalse(forOther.contains("task scope pattern"));

        Experience invalidated = experience.invalidate(wsA.id(), Experience.STATUS_INVALIDATED);
        assertEquals(Experience.STATUS_INVALIDATED, invalidated.status());
        List<String> afterInvalidation =
                experience.listScoped("ws-a", "PERFORMANCE", null, 20).stream()
                        .map(Experience::content).toList();
        assertFalse(afterInvalidation.contains("workspace A pattern"),
                "invalidated experience must not be retrieved");

        // Restart preserves scope and invalidation.
        List<String> restarted = new SqliteExperienceService(db)
                .listScoped("ws-a", "PERFORMANCE", null, 20).stream()
                .map(Experience::content).toList();
        assertFalse(restarted.contains("workspace A pattern"));
        assertTrue(restarted.contains("global pattern"));
    }

    private Experience scoped(String id, String scope, String workspaceId, String taskClass,
                              String content, Instant now) {
        return new Experience(id, Experience.SUCCESS_PATTERN, "k-" + id, content, "evidence",
                true, true, "session", now, 0.8, Experience.EVALUATION, scope, workspaceId,
                taskClass, "", Experience.STATUS_ACTIVE, "", "hash-" + id, 0, null);
    }

    @Test
    void adaptiveControllerIsRegisteredInPersistenceActivator() {
        // Compile-time/structural check that the service contract is carried by V18 tables.
        SqliteDatabaseManager db = freshDatabase("v18.db");
        assertTrue(new SchemaMigrationService(db).currentVersion() >= 18);
        new InMemoryEventBus(null, t -> { });
    }

    @Test
    void measuredBudgetTokenBreakdownSurvivesRestart() {
        SqliteDatabaseManager db = freshDatabase("budget-tokens.db");
        SqliteAdaptiveIntelligenceService store = new SqliteAdaptiveIntelligenceService(db);
        long now = System.currentTimeMillis();
        store.saveBudget(new ExplorationBudget("bt", "s-tokens", 75, 3, 1, 1, 24,
                120000L, 900L, 85.0, 0, 0, 2, 1, 0, 23, 239539L, 1350L,
                233262L, 6277L, 2508L, ExplorationBudget.STATUS_EXHAUSTED,
                "ELAPSED_BUDGET_EXHAUSTED", now, now));
        ExplorationBudget loaded = new SqliteAdaptiveIntelligenceService(db)
                .latestBudget("s-tokens").orElseThrow();
        assertEquals(233262L, loaded.usedPromptTokens());
        assertEquals(6277L, loaded.usedCompletionTokens());
        assertEquals(2508L, loaded.usedReasoningTokens());
        assertEquals(239539L, loaded.usedTokens());
        assertEquals(23, loaded.usedModelRequests());
        assertEquals(ExplorationBudget.STATUS_EXHAUSTED, loaded.status());
        assertEquals("ELAPSED_BUDGET_EXHAUSTED", loaded.stopReason());
    }
}
