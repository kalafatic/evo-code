package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.recovery.CandidateRecoveryService;
import eu.kalafatic.evocode.persistence.service.SqliteCandidateService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Candidate recovery (Priority 3): in-flight candidates (IMPLEMENTING/PROPOSED) are reconciled
 * to INTERRUPTED on restart, while terminal candidates (SELECTED/REJECTED/INTEGRATED) are
 * preserved untouched.
 */
class CandidateRecoveryTest {

    @TempDir
    Path temp;

    @Test
    void reconcilesInterruptedCandidatesOnRestart() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("cr.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        SqliteCandidateService candidates = new SqliteCandidateService(db);

        var ws = workspaces.createWorkspace("w", WorkspaceMode.LOCAL, null);
        var s = sessions.createSession(new SessionService.CreateSessionRequest(
                "s", ws.id(), null, null, null, null));
        String sessionId = s.getId();
        sessions.transition(sessionId, SessionState.RUNNING);

        candidates.record(candidate("imp", sessionId, Candidate.IMPLEMENTING, "ref-1"));
        candidates.record(candidate("proposed", sessionId, Candidate.PROPOSED, "ref-1"));
        candidates.record(candidate("selected", sessionId, Candidate.SELECTED, "ref-1"));
        candidates.record(candidate("rejected", sessionId, Candidate.REJECTED, "ref-1"));

        int reconciled = new CandidateRecoveryService(sessions, workspaces, candidates)
                .recover();
        assertEquals(2, reconciled);

        assertEquals(Candidate.INTERRUPTED, candidates.get("imp").orElseThrow().state());
        assertEquals(Candidate.INTERRUPTED, candidates.get("proposed").orElseThrow().state());
        assertEquals(Candidate.SELECTED, candidates.get("selected").orElseThrow().state(),
                "terminal candidates must be preserved");
        assertEquals(Candidate.REJECTED, candidates.get("rejected").orElseThrow().state());
    }

    private Candidate candidate(String id, String sessionId, String state, String baselineRef) {
        return new Candidate(id, sessionId, null, 1, null, null, "c", "approach",
                "/tmp/" + id, state, null, Instant.now(), Instant.now(), baselineRef);
    }
}
