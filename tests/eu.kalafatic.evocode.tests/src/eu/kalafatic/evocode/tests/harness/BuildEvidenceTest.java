package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.process.ExecutionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.BuildTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteBuildResultService;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Proves the build/test tools are now connected to the durable verification-evidence
 * store: a real {@code run_build} executes an actual OS process and its result is
 * persisted as a {@link BuildResult} attributable to session, repository and agent run.
 */
class BuildEvidenceTest {

    @TempDir
    Path temp;

    @Test
    void buildToolRecordsPersistentEvidence() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        Files.createDirectories(repoDir);
        // A fake, self-contained build script so the build runs fast and deterministically.
        Path mvnw = repoDir.resolve("mvnw");
        Files.writeString(mvnw, "#!/bin/sh\necho BUILD OK\nexit 0\n");
        mvnw.toFile().setExecutable(true);
        Files.writeString(repoDir.resolve("pom.xml"), "<project/>");

        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        git.commit(repoDir, "seed", "T", "t@example.org");

        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager database = new SqliteDatabaseManager(temp.resolve("ev.db"));
        new SchemaMigrationService(database).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(database, bus);
        SqliteSessionService sessions = new SqliteSessionService(database, bus, workspaces);

        Workspace workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                root.toString());
        workspace = workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        Session session = sessions.createSession(new SessionService.CreateSessionRequest(
                "build", workspace.id(), null, null, null, null));
        Session running = sessions.transition(session.getId(), SessionState.RUNNING);

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);

        SqliteBuildResultService results = new SqliteBuildResultService(database);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new BuildTool(new ExecutionService(), () -> results));
        ToolEngine toolEngine = new ToolEngine(registry, bus);

        ToolContext ctx = new ToolContext(running, workspace, root, ops, null,
                () -> false, m -> {}, null, "agent-run-1");
        toolEngine.execute(ctx, "run_build", Map.of("repository", "project"));

        var recorded = results.listBySession(session.getId());
        assertEquals(1, recorded.size());
        assertEquals(BuildResult.KIND_BUILD, recorded.get(0).kind());
        assertEquals(BuildResult.OUTCOME_SUCCESS, recorded.get(0).outcome());
        assertEquals("p1", recorded.get(0).repositoryId());
        assertEquals("agent-run-1", recorded.get(0).agentRunId());
    }
}
