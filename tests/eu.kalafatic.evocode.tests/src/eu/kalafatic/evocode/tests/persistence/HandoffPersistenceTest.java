package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.Handoff;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteHandoffService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the durable structured-handoff store: handoffs persist, survive a reopen, and
 * the most recent handoff is the authoritative continuation artifact.
 */
class HandoffPersistenceTest {

    @TempDir
    Path temp;

    private SqliteDatabaseManager database;
    private SqliteHandoffService service;
    private String sessionId;

    @BeforeEach
    void setUp() {
        database = new SqliteDatabaseManager(temp.resolve("handoff.db"));
        new SchemaMigrationService(database).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(database, bus);
        SqliteSessionService sessions = new SqliteSessionService(database, bus, workspaces);
        var workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                temp.resolve("ws").toString());
        sessionId = sessions.createSession(new SessionService.CreateSessionRequest(
                "s", workspace.id(), null, null, null, null)).getId();
        service = new SqliteHandoffService(database);
    }

    @Test
    void handoffsPersistAndLatestWins() {
        service.record(new Handoff("h1", sessionId, "p1", "ar1", "add greet()",
                "RUNNING", "wrote Greeter", null, null, "src/Greeter.java", null, null,
                "evaluate", Instant.now()));
        service.record(new Handoff("h2", sessionId, "p1", "ar2", "add greet()",
                "RUNNING", "reworked Greeter", null, null, "src/Greeter.java", null, null,
                "evaluate", Instant.now()));

        SqliteHandoffService reopened = new SqliteHandoffService(database);
        assertEquals(2, reopened.listBySession(sessionId).size());
        var latest = reopened.latest(sessionId).orElseThrow();
        assertEquals("h2", latest.id());
        assertTrue(latest.completedWork().contains("reworked"));
        assertTrue(latest.modifiedFiles().contains("src/Greeter.java"));
        assertEquals("evaluate", latest.recommendedNextAction());
    }
}
