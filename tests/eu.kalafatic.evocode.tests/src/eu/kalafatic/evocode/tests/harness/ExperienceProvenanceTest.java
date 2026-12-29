package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.Experience;
import eu.kalafatic.evocode.harness.memory.ExperienceMemory;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteExperienceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Experience provenance (Priority 4): independently verified success, human-accepted
 * success, and unverified observations are recorded with distinct provenance so retrieval
 * never conflates the three.
 */
class ExperienceProvenanceTest {

    @TempDir
    Path temp;

    @Test
    void distinguishesEvaluationAcceptanceAndObservation() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("prov.db"));
        new SchemaMigrationService(db).migrate();
        SqliteExperienceService service = new SqliteExperienceService(db);
        ExperienceMemory memory = new ExperienceMemory(() -> service,
                new InMemoryEventBus(null, t -> {}));

        memory.recordSuccess("evaluated task", "verified by evaluator", "PASS", "s1");
        memory.recordAccepted("accepted task", "human approved", "alice", "s1");
        memory.recordKnowledge("observed task", "seen but not verified", "s1");

        List<Experience> all = service.list(null);
        assertEquals(3, all.size());

        Experience evaluated = find(all, "verified by evaluator");
        Experience accepted = find(all, "human approved");
        Experience observed = find(all, "seen but not verified");

        assertTrue(evaluated.verified());
        assertEquals(Experience.EVALUATION, evaluated.provenance());

        assertTrue(accepted.verified());
        assertEquals(Experience.ACCEPTANCE, accepted.provenance());

        assertFalse(observed.verified());
        assertEquals(Experience.OBSERVED, observed.provenance());
    }

    private static Experience find(List<Experience> all, String content) {
        return all.stream().filter(e -> e.content().equals(content)).findFirst()
                .orElseThrow();
    }
}
