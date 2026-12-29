package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.Intervention;
import eu.kalafatic.evocode.harness.intervention.InterventionProcessor;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteInterventionService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Interactive engineering intervention (Priority 2): the full receive → persist → analyze →
 * decide lifecycle, with discussion clearly distinguished from instructions that authorize
 * source modification, all durable and revision-bound.
 */
class InterventionTest {

    @TempDir
    Path temp;

    private Intervention intervention(String sessionId, String kind, String content,
                                      String sourceRef, String candidateId) {
        return new Intervention(UUID.randomUUID().toString(), sessionId, kind, content,
                sourceRef, candidateId, null, Intervention.RECEIVED, null, null,
                Instant.now(), null);
    }

    @Test
    void distinguishesDiscussionFromInstructionAndPersists() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("iv.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        var ws = workspaces.createWorkspace("w", eu.kalafatic.evocode.core.model.WorkspaceMode.LOCAL,
                null);
        var s = sessions.createSession(new eu.kalafatic.evocode.core.service.SessionService
                .CreateSessionRequest("s1", ws.id(), null, null, null, null));
        String sessionId = s.getId();

        SqliteInterventionService service = new SqliteInterventionService(db);
        InterventionProcessor processor = new InterventionProcessor(() -> service, bus);

        // Discussion: a comment does not authorize modification.
        Intervention comment = intervention(sessionId, Intervention.COMMENT, "looks good",
                "src/Greeter.java@rev-1", null);
        comment = service.record(comment);
        comment = processor.process(comment);
        assertEquals(Intervention.ANALYZED, comment.status());
        assertEquals("NO_SOURCE_CHANGE", comment.decision());
        assertFalse(comment.authorizesModification());

        // Instruction: a change request authorizes modification and replans.
        Intervention change = intervention(sessionId, Intervention.CHANGE_REQUEST,
                "reuse the existing TokenManager", "src/TokenManager.java@rev-3", "cand-1");
        change = service.record(change);
        change = processor.process(change);
        assertEquals(Intervention.ACCEPTED, change.status());
        assertEquals("REPLAN", change.decision());
        assertTrue(change.authorizesModification());

        // Durable: both survive, ordered, revision-bound and candidate-bound.
        var all = service.listBySession(sessionId);
        assertEquals(2, all.size());
        assertTrue(all.stream().anyMatch(i -> i.kind().equals(Intervention.COMMENT)));
        assertTrue(all.stream().anyMatch(i -> i.kind().equals(Intervention.CHANGE_REQUEST)));
        var persisted = service.get(change.id()).orElseThrow();
        assertEquals("src/TokenManager.java@rev-3", persisted.sourceReference());
        assertEquals("cand-1", persisted.targetCandidateId());
        assertEquals("REPLAN", persisted.decision());
    }
}
