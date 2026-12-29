package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.Strategy;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.strategy.StrategyPlanner;
import eu.kalafatic.evocode.harness.strategy.StrategyProposer;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteProcessService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Context-driven strategy generation: a proposer (model or otherwise) contributes materially
 * different alternatives beyond the fixed catalog, which is preserved as the baseline.
 */
class StrategyProposerTest {

    @TempDir
    Path temp;

    @Test
    void contextDrivenProposalIsSelectedOverCatalogBaseline() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("sp.db"));
        new SchemaMigrationService(db).migrate();
        SqliteProcessService processes = new SqliteProcessService(db);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});

        var process = processes.ensureProcess("s1", "Refactor the Greeter module.");
        Strategy parent = processes.recordStrategy(process.id(), null, "Initial strategy",
                "original approach", Strategy.EXECUTING);

        StrategyPlanner planner = new StrategyPlanner(() -> processes, bus);
        StrategyProposer proposer = context -> {
            // The context reaches the proposer: the failed attempt and findings are present.
            assertTrue(context.previousAttempt().contains("Initial strategy"));
            assertTrue(context.findings().contains("coupling"));
            return List.of(new StrategyPlanner.Approach("Use a visitor pattern",
                    "Refactor with a visitor to decouple operations.", new String[0]));
        };
        planner.setProposer(() -> proposer);

        EvaluationEngine.Evaluation evaluation = new EvaluationEngine.Evaluation(
                EvaluationEngine.Verdict.NEEDS_REWORK, "coupling too high", "high",
                "reduce coupling", "fake", "fake-model", "raw");

        StrategyPlanner.Plan plan = planner.plan("s1", parent, evaluation);

        assertEquals("Use a visitor pattern", plan.selected().name(),
                "context-driven proposal should be selected over the catalog baseline");
        assertFalse(plan.rejectedNames().isEmpty(), "catalog baseline must remain as rejected");
    }
}
