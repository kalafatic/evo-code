package eu.kalafatic.evocode.tests.config;

import eu.kalafatic.evocode.config.routing.AdaptiveModelSelector;
import eu.kalafatic.evocode.config.routing.ModelSelection;
import eu.kalafatic.evocode.core.model.ModelPerformance;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteModelPerformanceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Model performance is connected to actual model/provider selection: observed success and
 * latency rank candidates, so automatic routing prefers models that have performed well.
 */
class AdaptiveModelSelectorTest {

    @TempDir
    Path temp;

    private ModelPerformance sample(String provider, String model, boolean success,
                                    long durationMs) {
        return sample(provider, model, success, durationMs, null);
    }

    private ModelPerformance sample(String provider, String model, boolean success,
                                    long durationMs, String verdict) {
        return new ModelPerformance(UUID.randomUUID().toString(), provider, model, "s1",
                "run-" + UUID.randomUUID(), "EVALUATOR", success, verdict, durationMs, 1, "",
                Instant.now());
    }

    @Test
    void selectsModelWithBetterObservedPerformance() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("perf.db"));
        new SchemaMigrationService(db).migrate();
        SqliteModelPerformanceService service = new SqliteModelPerformanceService(db);
        for (int i = 0; i < 3; i++) {
            service.record(sample("good", "m1", true, 200));
            service.record(sample("bad", "m2", false, 200));
        }

        AdaptiveModelSelector selector = new AdaptiveModelSelector(() -> service);
        ModelSelection selected = selector.select(List.of(
                new ModelSelection("bad", "m2"),
                new ModelSelection("good", "m1")));
        assertEquals("good", selected.providerId(),
                "the model with a better success history must be selected");
        assertEquals("m1", selected.modelId());
    }

    @Test
    void evaluationVerdictOutweighsRawSuccess() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("verdict.db"));
        new SchemaMigrationService(db).migrate();
        SqliteModelPerformanceService service = new SqliteModelPerformanceService(db);
        // Both models "succeed", but A is independently PASS-verified while B is only
        // PASS_WITH_LIMITATIONS. The verified model must be preferred.
        for (int i = 0; i < 3; i++) {
            service.record(sample("a", "m1", true, 200, "PASS"));
            service.record(sample("b", "m2", true, 200, "PASS_WITH_LIMITATIONS"));
        }

        AdaptiveModelSelector selector = new AdaptiveModelSelector(() -> service);
        ModelSelection selected = selector.select(List.of(
                new ModelSelection("b", "m2"),
                new ModelSelection("a", "m1")));
        assertEquals("a", selected.providerId(),
                "independent PASS verification must outweigh a mere PASS_WITH_LIMITATIONS");
    }
}
