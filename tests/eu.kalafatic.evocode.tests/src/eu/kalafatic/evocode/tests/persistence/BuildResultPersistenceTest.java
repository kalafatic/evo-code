package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteBuildResultService;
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
 * Verifies the durable build/test result store: build results persist, survive a reopen,
 * and are queryable per session/repository/kind. This is the verification-evidence store
 * that feeds the independent evaluator and the completion authority.
 */
class BuildResultPersistenceTest {

    @TempDir
    Path temp;

    private SqliteDatabaseManager database;
    private SqliteBuildResultService service;
    private String sessionId;

    @BeforeEach
    void setUp() {
        database = new SqliteDatabaseManager(temp.resolve("build.db"));
        new SchemaMigrationService(database).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(database, bus);
        SqliteSessionService sessions = new SqliteSessionService(database, bus, workspaces);
        var workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                temp.resolve("ws").toString());
        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "s", workspace.id(), null, null, null, null));
        sessionId = session.getId();
        service = new SqliteBuildResultService(database);
    }

    @Test
    void buildResultsPersistAndSurviveReopen() {
        service.record(new BuildResult("b1", sessionId, "r1", "ar1", null,
                BuildResult.KIND_BUILD, "mvn -B verify", "/repo", BuildResult.OUTCOME_SUCCESS,
                0, null, null, null, "BUILD SUCCESS", Instant.now(), Instant.now()));
        service.record(new BuildResult("b2", sessionId, "r1", "ar1", null,
                BuildResult.KIND_TEST, "mvn -B test", "/repo", BuildResult.OUTCOME_FAILED,
                1, 10, 3, 0, "Tests FAILED", Instant.now(), Instant.now()));

        SqliteBuildResultService reopened = new SqliteBuildResultService(database);
        assertEquals(2, reopened.listBySession(sessionId).size());

        var build = reopened.latest(sessionId, "r1", BuildResult.KIND_BUILD).orElseThrow();
        assertEquals(BuildResult.OUTCOME_SUCCESS, build.outcome());
        assertTrue(build.succeeded());

        var test = reopened.latest(sessionId, "r1", BuildResult.KIND_TEST).orElseThrow();
        assertEquals(BuildResult.OUTCOME_FAILED, test.outcome());
        assertEquals(3, test.testsFailed());

        assertTrue(reopened.latest(sessionId, "other-repo", BuildResult.KIND_BUILD).isEmpty());
        assertTrue(reopened.listBySession("unknown").isEmpty());
    }
}
