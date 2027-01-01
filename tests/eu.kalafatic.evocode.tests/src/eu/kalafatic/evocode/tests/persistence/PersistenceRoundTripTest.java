package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.InvalidStateTransitionException;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP5.7 gate: sessions and workspaces survive database reopen (simulated restart).
 */
class PersistenceRoundTripTest {

    @TempDir
    Path temp;

    private SqliteDatabaseManager database;
    private InMemoryEventBus bus;
    private SqliteWorkspaceService workspaceService;
    private SqliteSessionService sessionService;

    @BeforeEach
    void setUp() {
        database = new SqliteDatabaseManager(temp.resolve("evo-code.db"));
        new SchemaMigrationService(database).migrate();
        bus = new InMemoryEventBus(null, t -> {});
        workspaceService = new SqliteWorkspaceService(database, bus);
        sessionService = new SqliteSessionService(database, bus, workspaceService);
    }

    @Test
    void migrationIsIdempotentAndVersioned() {
        new SchemaMigrationService(database).migrate();
        new SchemaMigrationService(database).migrate();
        assertEquals(19, new SchemaMigrationService(database).currentVersion());
    }

    @Test
    void sessionsAndMessagesSurviveRestart() {
        var workspace = workspaceService.createWorkspace("family", WorkspaceMode.LOCAL,
                temp.resolve("ws").toString());
        workspaceService.addRepository(workspace.id(), new RepositoryRef("r1", "evo",
                temp.resolve("evo").toString(), null, "master",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));

        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "persist me", workspace.id(), "ollama", "qwen", AgentRole.MAIN, null));
        sessionService.transition(session.getId(), SessionState.RUNNING);
        sessionService.appendMessage(session.getId(), MessageRole.USER, "hello");
        sessionService.appendMessage(session.getId(), MessageRole.ASSISTANT, "hi there");
        sessionService.transition(session.getId(), SessionState.COMPLETED);

        // Simulated restart: fresh service instances over the same database file.
        SqliteWorkspaceService restartedWorkspace =
                new SqliteWorkspaceService(database, bus);
        SqliteSessionService restartedSession =
                new SqliteSessionService(database, bus, restartedWorkspace);

        var loaded = restartedSession.getSession(session.getId()).orElseThrow();
        assertEquals("persist me", loaded.getTitle());
        assertEquals(SessionState.COMPLETED, loaded.getState());

        var messages = restartedSession.listMessages(session.getId());
        assertEquals(2, messages.size());
        assertEquals("hello", messages.get(0).content());
        assertEquals(1, messages.get(0).sequence());
        assertEquals(2, messages.get(1).sequence());

        var loadedWorkspace = restartedWorkspace.getWorkspace(workspace.id()).orElseThrow();
        assertEquals(1, loadedWorkspace.repositories().size());
        assertEquals("evo", loadedWorkspace.repositories().get(0).name());
    }

    @Test
    void invalidTransitionRejected() {
        var workspace = workspaceService.createWorkspace("w2", WorkspaceMode.LOCAL, null);
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "t", workspace.id(), null, null, null, null));
        assertThrows(InvalidStateTransitionException.class,
                () -> sessionService.transition(session.getId(), SessionState.COMPLETED));
        assertEquals(SessionState.CREATED,
                sessionService.getSession(session.getId()).orElseThrow().getState());
    }

    @Test
    void unknownWorkspaceRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> sessionService.createSession(new SessionService.CreateSessionRequest(
                        "t", "nope", null, null, null, null)));
    }

    @Test
    void workspaceRootPathCanBeRepairedAndSurvivesRestart() {
        var ws = workspaceService.createWorkspace("broken", WorkspaceMode.LOCAL, null);
        Path root = temp.resolve("repaired-root");
        var repaired = workspaceService.setRootPath(ws.id(), root.toString());
        assertEquals(root.toString(), repaired.rootPath());

        SqliteWorkspaceService restarted = new SqliteWorkspaceService(database, bus);
        assertEquals(root.toString(),
                restarted.getWorkspace(ws.id()).orElseThrow().rootPath());
        assertThrows(IllegalArgumentException.class,
                () -> restarted.setRootPath("missing-workspace", root.toString()));
    }

    @Test
    void workspaceCanBeRenamedAndRemovedWithItsSessionHistory() {
        var ws = workspaceService.createWorkspace("old-name", WorkspaceMode.LOCAL,
                temp.resolve("root").toString());
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "s", ws.id(), null, null, null, null));
        sessionService.appendMessage(session.getId(), MessageRole.USER, "hello");

        var renamed = workspaceService.renameWorkspace(ws.id(), "new-name");
        assertEquals("new-name", renamed.name());
        assertEquals("new-name",
                workspaceService.getWorkspace(ws.id()).orElseThrow().name());

        workspaceService.deleteWorkspace(ws.id());
        assertTrue(workspaceService.getWorkspace(ws.id()).isEmpty());
        assertTrue(sessionService.getSession(session.getId()).isEmpty());
        assertTrue(sessionService.listMessages(session.getId()).isEmpty());
        // idempotent
        workspaceService.deleteWorkspace(ws.id());
    }

    @Test
    void workspaceRegistryPersistence() {        var ws = workspaceService.createWorkspace("multi", WorkspaceMode.LOCAL,
                temp.resolve("root").toString());
        workspaceService.addRepository(ws.id(), new RepositoryRef("a", "repo-a",
                temp.resolve("a").toString(), "https://example.org/a.git", "main",
                RepositoryAccessPolicy.READ_ONLY, Instant.now()));
        workspaceService.addRepository(ws.id(), new RepositoryRef("b", "repo-b",
                temp.resolve("b").toString(), null, "master",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));

        SqliteWorkspaceService restarted = new SqliteWorkspaceService(database, bus);
        var loaded = restarted.getWorkspace(ws.id()).orElseThrow();
        assertEquals(2, loaded.repositories().size());
        assertTrue(loaded.repositories().stream()
                .anyMatch(r -> r.name().equals("repo-a") && r.isReadOnly()));

        var removed = restarted.removeRepository(ws.id(), "a");
        assertEquals(1, removed.repositories().size());
        assertThrows(IllegalArgumentException.class,
                () -> restarted.addRepository(ws.id(), new RepositoryRef("b2", "repo-b",
                        temp.resolve("b2").toString(), null, null,
                        RepositoryAccessPolicy.READ_WRITE, Instant.now())));
    }
}
