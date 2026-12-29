package eu.kalafatic.evocode.tests.server;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.CleanupCategory;
import eu.kalafatic.evocode.core.service.CleanupCategorySummary;
import eu.kalafatic.evocode.core.service.CleanupExecutionResult;
import eu.kalafatic.evocode.core.service.CleanupManifestSummary;
import eu.kalafatic.evocode.core.service.CleanupPreview;
import eu.kalafatic.evocode.core.service.CleanupScope;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteAttachmentService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.server.EvoCodeCleanupService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Isolated unified CLEAN tests for EVO-Code: retention policy, timestamp fallback/ties,
 * session/chat/project/repository cleanup, preservation of active resources and actual
 * Git working trees, cache/orphan cleanup, idempotent/repeat and resume behavior,
 * SQLite integrity and post-clean operability. All fixtures live under @TempDir; no
 * production data or Git commands are used.
 */
class UnifiedCleanServiceTest {

    @TempDir
    Path temp;

    @Test
    void settingsRetentionKeepsTenNewestAndHandlesInvalidTimestamps() throws Exception {
        System.clearProperty("evo.code.config.dir");
        Path dataDir = temp.resolve("settings-1");
        Files.createDirectories(dataDir);
        StringBuilder agents = new StringBuilder("{\"defaultAgentId\":\"agent-01\",\"agents\":[");
        for (int i = 0; i < 12; i++) {
            if (i > 0) {
                agents.append(',');
            }
            String day = String.format("%02d", i + 1);
            agents.append("{\"id\":\"agent-").append(String.format("%02d", i))
                    .append("\",\"name\":\"A").append(i)
                    .append("\",\"updatedAt\":\"2026-01-").append(day)
                    .append("T00:00:00Z\"}");
        }
        // Invalid updatedAt falls back to valid createdAt (2026-01-13 -> newest).
        agents.append(",{\"id\":\"agent-12\",\"name\":\"A12\",\"updatedAt\":\"bad\",")
                .append("\"createdAt\":\"2026-01-13T00:00:00Z\"}");
        // No timestamps -> epoch 0 fallback (oldest).
        agents.append(",{\"id\":\"agent-13\",\"name\":\"A13\"}]}");
        Files.writeString(dataDir.resolve("agents.json"), agents.toString());

        EvoCodeCleanupService service = new EvoCodeCleanupService(dataDir);
        CleanupPreview preview = service.preview(CleanupScope.SETTINGS);
        CleanupCategorySummary settings = preview.category(CleanupCategory.SETTINGS);
        assertEquals(14, settings.found());
        assertEquals(10, settings.retained());
        assertEquals(4, settings.toDelete());

        assertThrows(IllegalArgumentException.class,
                () -> service.execute(preview.operationId(), CleanupScope.SETTINGS, false));
        assertThrows(IllegalArgumentException.class,
                () -> service.execute("clean-unknown", CleanupScope.SETTINGS, true));

        CleanupExecutionResult result = service.execute(preview.operationId(),
                CleanupScope.SETTINGS, true);
        assertEquals("COMPLETED", result.status());
        String cleaned = Files.readString(dataDir.resolve("agents.json"));
        for (int i = 3; i <= 12; i++) {
            assertTrue(cleaned.contains("agent-" + String.format("%02d", i)),
                    "expected retained agent-" + i);
        }
        assertFalse(cleaned.contains("agent-00"));
        assertFalse(cleaned.contains("agent-01"));
        assertFalse(cleaned.contains("agent-02"));
        assertFalse(cleaned.contains("agent-13"));
        // Default selected id was deleted (agent-01) -> selection cleared, not dangling.
        assertFalse(cleaned.contains("defaultAgentId"));

        // Preview manifest was persisted and is listed/readable.
        List<CleanupManifestSummary> manifests = service.listManifests();
        assertTrue(manifests.stream().anyMatch(m -> m.operationId()
                .equals(preview.operationId()) && "COMPLETED".equals(m.status())));
        assertTrue(service.readManifest(preview.operationId()).orElse("")
                .contains(preview.operationId()));

        // Idempotent repeated CLEAN: no further deletions, still succeeds.
        CleanupPreview again = service.preview(CleanupScope.SETTINGS);
        assertEquals(0, again.category(CleanupCategory.SETTINGS).toDelete());
        assertEquals(10, again.category(CleanupCategory.SETTINGS).retained());
        assertEquals("COMPLETED",
                service.execute(again.operationId(), CleanupScope.SETTINGS, true).status());
    }

    @Test
    void settingsRetentionTieBreakAndFewerThanTen() throws Exception {
        Path tieDir = temp.resolve("settings-tie");
        Files.createDirectories(tieDir);
        StringBuilder tie = new StringBuilder("{\"agents\":[");
        for (int i = 0; i < 11; i++) {
            if (i > 0) {
                tie.append(',');
            }
            tie.append("{\"id\":\"agent-").append(String.format("%02d", i))
                    .append("\",\"updatedAt\":\"2026-02-01T00:00:00Z\"}");
        }
        tie.append("]}");
        Files.writeString(tieDir.resolve("agents.json"), tie.toString());
        EvoCodeCleanupService tieService = new EvoCodeCleanupService(tieDir);
        CleanupPreview tiePreview = tieService.preview(CleanupScope.SETTINGS);
        assertEquals(10, tiePreview.category(CleanupCategory.SETTINGS).retained());
        assertEquals(1, tiePreview.category(CleanupCategory.SETTINGS).toDelete());
        tieService.execute(tiePreview.operationId(), CleanupScope.SETTINGS, true);
        String cleaned = Files.readString(tieDir.resolve("agents.json"));
        assertTrue(cleaned.contains("agent-00"));
        assertTrue(cleaned.contains("agent-09"));
        assertFalse(cleaned.contains("agent-10"));

        Path fewDir = temp.resolve("settings-few");
        Files.createDirectories(fewDir);
        Files.writeString(fewDir.resolve("profiles.json"),
                "{\"profiles\":[{\"id\":\"p0\",\"updatedAt\":\"2026-01-01T00:00:00Z\"},"
                        + "{\"id\":\"p1\"},{\"id\":\"p2\"},{\"id\":\"p3\"}]}");
        EvoCodeCleanupService fewService = new EvoCodeCleanupService(fewDir);
        CleanupPreview fewPreview = fewService.preview(CleanupScope.SETTINGS);
        assertEquals(4, fewPreview.category(CleanupCategory.SETTINGS).retained());
        assertEquals(0, fewPreview.category(CleanupCategory.SETTINGS).toDelete());
        fewService.execute(fewPreview.operationId(), CleanupScope.SETTINGS, true);
        String profiles = Files.readString(fewDir.resolve("profiles.json"));
        assertTrue(profiles.contains("p0") && profiles.contains("p3"));
    }

    @Test
    void evoCodeConfigRetentionAndBackupRetention() throws Exception {
        System.clearProperty("evo.code.config.dir");
        Path dataDir = temp.resolve("evo-config");
        Path configDir = dataDir.resolve("evo-code").resolve("config");
        Path backupDir = configDir.resolve("backups");
        Files.createDirectories(backupDir);

        StringBuilder providers = new StringBuilder();
        for (String builtin : List.of("enr", "ollama", "openai-compatible")) {
            providers.append("\"").append(builtin).append("\":{},");
        }
        for (int i = 0; i < 12; i++) {
            if (i > 0) {
                providers.append(',');
            }
            providers.append("\"prov-").append(String.format("%02d", i))
                    .append("\":{\"updatedAt\":\"2026-03-")
                    .append(String.format("%02d", i + 1)).append("T00:00:00Z\"}");
        }
        StringBuilder profiles = new StringBuilder("\"DEFAULT\":{\"builtIn\":true},");
        for (int i = 0; i < 12; i++) {
            if (i > 0) {
                profiles.append(',');
            }
            profiles.append("\"prof-").append(String.format("%02d", i))
                    .append("\":{\"updatedAt\":\"2026-04-")
                    .append(String.format("%02d", i + 1)).append("T00:00:00Z\"}");
        }
        StringBuilder agents = new StringBuilder();
        for (String builtin : List.of("ARCHITECT", "BUILD", "TESTER", "REVIEWER")) {
            agents.append("\"").append(builtin).append("\":{},");
        }
        for (int i = 0; i < 12; i++) {
            if (i > 0) {
                agents.append(',');
            }
            agents.append("\"ag-").append(String.format("%02d", i))
                    .append("\":{\"updatedAt\":\"2026-05-")
                    .append(String.format("%02d", i + 1)).append("T00:00:00Z\"}");
        }
        StringBuilder aliases = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            if (i > 0) {
                aliases.append(',');
            }
            aliases.append("\"alias-").append(String.format("%02d", i))
                    .append("\":\"model-").append(i).append("\"");
        }
        String config = "{"
                + "\"owner\":\"EVO-CODE\",\"schemaVersion\":1,\"revision\":1,"
                + "\"activeProfile\":\"DEFAULT\","
                + "\"providers\":{" + providers + "},"
                + "\"profiles\":{" + profiles + "},"
                + "\"agents\":{" + agents + "},"
                + "\"models\":{\"defaultModelAlias\":\"alias-00\",\"agentModels\":{},"
                + "\"aliases\":{" + aliases + "},\"modelToProvider\":{},\"routes\":{}}"
                + "}";
        Files.writeString(configDir.resolve("evo-code-config.json"), config);

        for (int i = 0; i < 12; i++) {
            String name = "evo-code-config-20260101-0000"
                    + String.format("%02d", i) + "-000-pre-save-r1.json";
            Files.writeString(backupDir.resolve(name), "{\"revision\":1}");
        }

        EvoCodeCleanupService service = new EvoCodeCleanupService(dataDir);
        CleanupPreview preview = service.preview(CleanupScope.SETTINGS);
        CleanupCategorySummary settings = preview.category(CleanupCategory.SETTINGS);
        assertTrue(settings.toDelete() > 0);
        cleanups:
        for (var item : settings.items()) {
            if ("evo-config:backups".equals(item.subCategory())
                    && item.action() == eu.kalafatic.evocode.core.service.CleanupAction.DELETE) {
                assertTrue(item.reason().contains("backups"));
                break cleanups;
            }
        }

        CleanupExecutionResult result = service.execute(preview.operationId(),
                CleanupScope.SETTINGS, true);
        assertEquals("COMPLETED", result.status(), String.valueOf(result.items().stream()
                .filter(i -> "FAILED".equals(i.result())).map(i -> i.id() + ":"
                        + i.failureReason()).toList()));
        String cleaned = Files.readString(configDir.resolve("evo-code-config.json"));
        // Built-ins protected; 10 newest custom providers kept, 2 oldest deleted.
        assertTrue(cleaned.contains("enr") && cleaned.contains("ollama")
                && cleaned.contains("openai-compatible"));
        assertTrue(cleaned.contains("prov-11") && cleaned.contains("prov-02"));
        assertFalse(cleaned.contains("prov-01"));
        assertFalse(cleaned.contains("prov-00"));
        assertTrue(cleaned.contains("DEFAULT"));
        assertTrue(cleaned.contains("prof-11") && cleaned.contains("prof-02"));
        assertFalse(cleaned.contains("prof-01"));
        assertTrue(cleaned.contains("ARCHITECT") && cleaned.contains("ag-11")
                && cleaned.contains("ag-02"));
        assertFalse(cleaned.contains("ag-01"));
        assertTrue(cleaned.contains("alias-10"));
        assertFalse(cleaned.contains("alias-11"));

        List<Path> backups;
        try (var stream = Files.list(backupDir)) {
            backups = stream.filter(Files::isRegularFile).toList();
        }
        assertEquals(10, backups.size());
        assertTrue(backups.stream().anyMatch(p -> p.getFileName().toString()
                .contains("pre-clean")));

        // Repeated cleanup stays at 10 backups and succeeds.
        CleanupPreview again = service.preview(CleanupScope.SETTINGS);
        assertEquals(0, again.category(CleanupCategory.SETTINGS).toDelete());
        assertEquals("COMPLETED",
                service.execute(again.operationId(), CleanupScope.SETTINGS, true).status());
    }

    @Test
    void sessionsChatsProjectsRepositoriesCachesDeleteActiveReferencesAndPreserveGitTrees() throws Exception {
        Path dataDir = temp.resolve("db-case");
        Files.createDirectories(dataDir);
        SqliteDatabaseManager db = new SqliteDatabaseManager(dataDir.resolve("evo-code.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteAttachmentService attachments = new SqliteAttachmentService(db, dataDir);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        sessions.setAttachmentService(attachments);

        // Actual working trees / source repos on disk (must remain untouched).
        Path activeRepoDir = temp.resolve("active-repo");
        Path deleteRepoDir = temp.resolve("delete-repo");
        Path deleteWorkspaceDir = temp.resolve("delete-workspace");
        Files.createDirectories(activeRepoDir.resolve(".git"));
        Files.createDirectories(deleteRepoDir.resolve(".git"));
        Files.createDirectories(deleteWorkspaceDir.resolve(".git"));
        Files.writeString(activeRepoDir.resolve("Keep.java"), "class Keep {}");
        Files.writeString(deleteRepoDir.resolve("Source.java"), "class Source {}");
        Files.writeString(deleteWorkspaceDir.resolve("pom.xml"), "<project/>");
        Files.writeString(deleteRepoDir.resolve(".git/config"), "[core]");

        var activeWs = workspaces.createWorkspace("active-project", WorkspaceMode.LOCAL,
                activeRepoDir.toString());
        workspaces.addRepository(activeWs.id(), new RepositoryRef("repo-active",
                "active-repo", activeRepoDir.toString(), null, "main",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));
        var deleteWs = workspaces.createWorkspace("obsolete-project", WorkspaceMode.LOCAL,
                deleteWorkspaceDir.toString());
        workspaces.addRepository(deleteWs.id(), new RepositoryRef("repo-delete",
                "delete-repo", deleteRepoDir.toString(), null, "main",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));

        var activeSession = sessions.createSession(new SessionService.CreateSessionRequest(
                "active session", activeWs.id(), "enr", "m", AgentRole.MAIN, null));
        sessions.transition(activeSession.getId(), SessionState.RUNNING);
        sessions.appendMessage(activeSession.getId(), MessageRole.USER, "keep this chat");
        var activeAttachment = attachments.store(activeSession.getId(), "active.txt",
                "text/plain", "keep attachment".getBytes());

        var oldSession = sessions.createSession(new SessionService.CreateSessionRequest(
                "old session", deleteWs.id(), "enr", "m", AgentRole.MAIN, null));
        sessions.transition(oldSession.getId(), SessionState.RUNNING);
        sessions.appendMessage(oldSession.getId(), MessageRole.USER, "old chat");
        sessions.appendMessage(oldSession.getId(), MessageRole.ASSISTANT, "old answer");
        sessions.transition(oldSession.getId(), SessionState.COMPLETED);
        var oldAttachment = attachments.store(oldSession.getId(), "old.txt",
                "text/plain", "delete attachment".getBytes());

        Path candActive = dataDir.resolve("candidates").resolve("cand-active");
        Path candDelete = dataDir.resolve("candidates").resolve("cand-delete");
        Path candOrphanDir = dataDir.resolve("candidates").resolve("orphan-dir");
        for (Path dir : List.of(candActive, candDelete, candOrphanDir)) {
            Files.createDirectories(dir.resolve("work"));
            Files.writeString(dir.resolve("work/file.txt"), "worktree");
        }
        db.inTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO events(id, session_id, type, sequence, timestamp, data_json) "
                            + "VALUES (?,?,?,?,?,?)")) {
                ps.setString(1, "ev-active");
                ps.setString(2, activeSession.getId());
                ps.setString(3, "TEST");
                ps.setLong(4, 1);
                ps.setString(5, Instant.now().toString());
                ps.setString(6, "{}");
                ps.executeUpdate();
                ps.setString(1, "ev-delete");
                ps.setString(2, oldSession.getId());
                ps.executeUpdate();
                ps.setString(1, "ev-orphan");
                ps.setString(2, "missing-session");
                ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO candidates(id, session_id, worktree_root, created_at, updated_at) "
                            + "VALUES (?,?,?,?,?)")) {
                ps.setString(1, "cand-active");
                ps.setString(2, activeSession.getId());
                ps.setString(3, candActive.toString());
                ps.setString(4, Instant.now().toString());
                ps.setString(5, Instant.now().toString());
                ps.executeUpdate();
                ps.setString(1, "cand-delete");
                ps.setString(2, oldSession.getId());
                ps.setString(3, candDelete.toString());
                ps.executeUpdate();
            }
        });

        Path orphanAttachmentFile = dataDir.resolve("attachments").resolve("orphan-content");
        Files.writeString(orphanAttachmentFile, "orphan bytes");

        EvoCodeCleanupService service = new EvoCodeCleanupService(dataDir);
        CleanupPreview preview = service.preview(CleanupScope.GLOBAL);
        // CLEAN must delete active/blocked references too; none are left blocked.
        assertTrue(preview.category(CleanupCategory.SESSIONS).toDelete() >= 2);
        assertEquals(0, preview.category(CleanupCategory.SESSIONS).blocked());
        assertTrue(preview.category(CleanupCategory.CHATS).toDelete() >= 2);
        assertEquals(0, preview.category(CleanupCategory.CHATS).blocked());
        assertTrue(preview.category(CleanupCategory.PROJECTS).toDelete() >= 2);
        assertEquals(0, preview.category(CleanupCategory.PROJECTS).blocked());
        assertTrue(preview.category(CleanupCategory.REPOSITORY_REGISTRATIONS).toDelete() >= 2);
        assertEquals(0, preview.category(CleanupCategory.REPOSITORY_REGISTRATIONS).blocked());
        assertTrue(preview.category(CleanupCategory.CACHES).toDelete() >= 1);
        assertTrue(preview.category(CleanupCategory.EVO_MODEL_REGISTRATIONS).excluded() >= 1);
        assertTrue(preview.category(CleanupCategory.EVO_MODEL_ARTIFACTS).excluded() >= 1);

        CleanupExecutionResult result = service.execute(preview.operationId(),
                CleanupScope.GLOBAL, true);
        assertEquals("COMPLETED", result.status(), String.valueOf(result.items().stream()
                .filter(i -> "FAILED".equals(i.result())).map(i -> i.id() + ":"
                        + i.failureReason()).toList()));

        // Even active session/workspace/chat/attachment/candidate metadata is deleted.
        assertTrue(sessions.getSession(activeSession.getId()).isEmpty());
        assertTrue(attachments.find(activeAttachment.id()).isEmpty());
        assertFalse(Files.exists(Path.of(activeAttachment.storageRef())));
        assertTrue(workspaces.getWorkspace(activeWs.id()).isEmpty());
        assertEquals(0L, db.query(connection -> {
            try (var st = connection.createStatement();
                 var rs = st.executeQuery("SELECT COUNT(*) FROM repositories")) {
                rs.next();
                return rs.getLong(1);
            }
        }));
        assertFalse(Files.exists(candActive));

        // Obsolete session/chat/project/repo registrations also removed.
        assertTrue(sessions.getSession(oldSession.getId()).isEmpty());
        assertTrue(attachments.find(oldAttachment.id()).isEmpty());
        assertFalse(Files.exists(Path.of(oldAttachment.storageRef())));
        assertTrue(workspaces.getWorkspace(deleteWs.id()).isEmpty());
        assertFalse(Files.exists(candDelete));
        assertFalse(Files.exists(candOrphanDir));
        assertFalse(Files.exists(orphanAttachmentFile));

        // Actual Git working trees remain untouched.
        assertTrue(Files.isDirectory(activeRepoDir.resolve(".git")));
        assertTrue(Files.isRegularFile(activeRepoDir.resolve("Keep.java")));
        assertTrue(Files.isDirectory(deleteRepoDir.resolve(".git")));
        assertTrue(Files.isRegularFile(deleteRepoDir.resolve("Source.java")));
        assertTrue(Files.isRegularFile(deleteRepoDir.resolve(".git/config")));
        assertTrue(Files.isRegularFile(deleteWorkspaceDir.resolve("pom.xml")));
        assertTrue(Files.isDirectory(deleteWorkspaceDir.resolve(".git")));

        // SQLite valid and non-FK orphan metadata cleaned.
        assertEquals("ok", db.query(connection -> {
            try (var st = connection.createStatement();
                 var rs = st.executeQuery("PRAGMA integrity_check")) {
                return rs.next() ? rs.getString(1) : "";
            }
        }));
        assertEquals(0L, db.query(connection -> {
            try (var st = connection.createStatement();
                 var rs = st.executeQuery("SELECT COUNT(*) FROM events WHERE session_id NOT IN "
                         + "(SELECT id FROM sessions)")) {
                rs.next();
                return rs.getLong(1);
            }
        }));
        assertEquals(0L, db.query(connection -> {
            try (var st = connection.createStatement();
                 var rs = st.executeQuery("SELECT COUNT(*) FROM candidates "
                         + "WHERE session_id NOT IN (SELECT id FROM sessions)")) {
                rs.next();
                return rs.getLong(1);
            }
        }));

        // Operational after cleanup: new project/session/message can be created.
        var newWs = workspaces.createWorkspace("new-project", WorkspaceMode.LOCAL,
                temp.resolve("new-ws").toString());
        var newSession = sessions.createSession(new SessionService.CreateSessionRequest(
                "new session", newWs.id(), "enr", "m", AgentRole.MAIN, null));
        sessions.appendMessage(newSession.getId(), MessageRole.USER, "works again");
        assertEquals(1, sessions.listMessages(newSession.getId()).size());

        // Repeated CLEAN is safe/idempotent and still never touches source trees.
        CleanupPreview repeat = service.preview(CleanupScope.GLOBAL);
        CleanupExecutionResult repeated = service.execute(repeat.operationId(),
                CleanupScope.GLOBAL, true);
        assertEquals("COMPLETED", repeated.status());
        assertTrue(sessions.getSession(activeSession.getId()).isEmpty());
        assertTrue(Files.isRegularFile(deleteRepoDir.resolve("Source.java")));
        assertTrue(Files.isRegularFile(activeRepoDir.resolve("Keep.java")));
    }

    @Test
    void cleanDeletesActiveSessionAndWorkspaceReferencesWithoutForce() throws Exception {
        Path dataDir = temp.resolve("force-case");
        Files.createDirectories(dataDir);
        SqliteDatabaseManager db = new SqliteDatabaseManager(dataDir.resolve("evo-code.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteAttachmentService attachments = new SqliteAttachmentService(db, dataDir);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        sessions.setAttachmentService(attachments);

        Path activeRepoDir = temp.resolve("force-active-repo");
        Path waitingRepoDir = temp.resolve("force-waiting-repo");
        for (Path dir : List.of(activeRepoDir, waitingRepoDir)) {
            Files.createDirectories(dir.resolve(".git"));
            Files.writeString(dir.resolve("Keep.java"), "class Keep {}");
            Files.writeString(dir.resolve(".git/config"), "[core]");
        }
        var activeWs = workspaces.createWorkspace("force-active-project",
                WorkspaceMode.LOCAL, activeRepoDir.toString());
        workspaces.addRepository(activeWs.id(), new RepositoryRef("repo-force-active",
                "force-active-repo", activeRepoDir.toString(), null, "main",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));
        var waitingWs = workspaces.createWorkspace("force-waiting-project",
                WorkspaceMode.LOCAL, waitingRepoDir.toString());
        workspaces.addRepository(waitingWs.id(), new RepositoryRef("repo-force-waiting",
                "force-waiting-repo", waitingRepoDir.toString(), null, "main",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));

        var activeSession = sessions.createSession(new SessionService.CreateSessionRequest(
                "force active session", activeWs.id(), "enr", "m", AgentRole.MAIN, null));
        sessions.transition(activeSession.getId(), SessionState.RUNNING);
        sessions.appendMessage(activeSession.getId(), MessageRole.USER, "active chat");
        var activeAttachment = attachments.store(activeSession.getId(), "force.txt",
                "text/plain", "force attachment".getBytes());
        Path candActive = dataDir.resolve("candidates").resolve("force-cand-active");
        Files.createDirectories(candActive.resolve("work"));
        Files.writeString(candActive.resolve("work/file.txt"), "candidate");

        var waitingSession = sessions.createSession(new SessionService.CreateSessionRequest(
                "force waiting session", waitingWs.id(), "enr", "m", AgentRole.MAIN, null));
        sessions.transition(waitingSession.getId(), SessionState.RUNNING);
        sessions.transition(waitingSession.getId(), SessionState.WAITING_FOR_APPROVAL);
        sessions.appendMessage(waitingSession.getId(), MessageRole.USER, "waiting chat");

        db.inTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO events(id, session_id, type, sequence, timestamp, data_json) "
                            + "VALUES (?,?,?,?,?,?)")) {
                ps.setString(1, "ev-force-active");
                ps.setString(2, activeSession.getId());
                ps.setString(3, "TEST");
                ps.setLong(4, 1);
                ps.setString(5, Instant.now().toString());
                ps.setString(6, "{}");
                ps.executeUpdate();
                ps.setString(1, "ev-force-waiting");
                ps.setString(2, waitingSession.getId());
                ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO candidates(id, session_id, worktree_root, created_at, updated_at) "
                            + "VALUES (?,?,?,?,?)")) {
                ps.setString(1, "force-cand-active");
                ps.setString(2, activeSession.getId());
                ps.setString(3, candActive.toString());
                ps.setString(4, Instant.now().toString());
                ps.setString(5, Instant.now().toString());
                ps.executeUpdate();
            }
        });

        EvoCodeCleanupService service = new EvoCodeCleanupService(dataDir);
        CleanupPreview preview = service.preview(CleanupScope.GLOBAL);
        // Both RUNNING and WAITING_FOR_APPROVAL session references are planned DELETE
        // with no blocked items; CLEAN must remove them without requiring force.
        assertTrue(preview.category(CleanupCategory.SESSIONS).items().stream()
                .anyMatch(i -> i.id().equals(waitingSession.getId())
                        && i.action() == eu.kalafatic.evocode.core.service.CleanupAction.DELETE));
        assertTrue(preview.category(CleanupCategory.SESSIONS).items().stream()
                .anyMatch(i -> i.id().equals(activeSession.getId())
                        && i.action() == eu.kalafatic.evocode.core.service.CleanupAction.DELETE));
        assertEquals(0, preview.category(CleanupCategory.SESSIONS).blocked());
        assertEquals(0, preview.category(CleanupCategory.PROJECTS).blocked());
        assertEquals(0, preview.category(CleanupCategory.REPOSITORY_REGISTRATIONS).blocked());

        CleanupExecutionResult normal = service.execute(preview.operationId(),
                CleanupScope.GLOBAL, true);
        assertEquals("COMPLETED", normal.status(), String.valueOf(normal.items().stream()
                .filter(i -> "FAILED".equals(i.result())).map(i -> i.id() + ":"
                        + i.failureReason()).toList()));
        assertTrue(sessions.getSession(waitingSession.getId()).isEmpty());
        assertTrue(sessions.getSession(activeSession.getId()).isEmpty());
        assertTrue(workspaces.getWorkspace(waitingWs.id()).isEmpty());
        assertTrue(workspaces.getWorkspace(activeWs.id()).isEmpty());
        assertTrue(attachments.find(activeAttachment.id()).isEmpty());
        assertFalse(Files.exists(Path.of(activeAttachment.storageRef())));
        assertFalse(Files.exists(candActive));
        assertEquals(0L, db.query(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT COUNT(*) FROM repositories WHERE id IN (?,?)")) {
                ps.setString(1, "repo-force-active");
                ps.setString(2, "repo-force-waiting");
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        }));
        assertEquals(0L, db.query(connection -> {
            try (var st = connection.createStatement();
                 var rs = st.executeQuery("SELECT COUNT(*) FROM events WHERE session_id IN "
                         + "('" + activeSession.getId() + "','" + waitingSession.getId() + "')")) {
                rs.next();
                return rs.getLong(1);
            }
        }));
        // User source working trees and Git metadata are never deleted.
        assertTrue(Files.exists(activeRepoDir.resolve("Keep.java")));
        assertTrue(Files.exists(activeRepoDir.resolve(".git/config")));
        assertTrue(Files.exists(waitingRepoDir.resolve("Keep.java")));
        assertTrue(Files.exists(waitingRepoDir.resolve(".git/config")));
        assertEquals("ok", db.query(connection -> {
            try (var st = connection.createStatement();
                 var rs = st.executeQuery("PRAGMA integrity_check")) {
                return rs.next() ? rs.getString(1) : "";
            }
        }));

        // Explicit force flag remains accepted/backward-compatible and deletes blockers.
        var forceWs = workspaces.createWorkspace("force-new-project", WorkspaceMode.LOCAL,
                activeRepoDir.toString());
        var forceSession = sessions.createSession(new SessionService.CreateSessionRequest(
                "force new active", forceWs.id(), "enr", "m", AgentRole.MAIN, null));
        sessions.transition(forceSession.getId(), SessionState.RUNNING);
        CleanupPreview forcePreview = service.preview(CleanupScope.GLOBAL);
        CleanupExecutionResult forced = service.execute(forcePreview.operationId(),
                CleanupScope.GLOBAL, true, true);
        assertEquals("COMPLETED", forced.status());
        assertTrue(sessions.getSession(forceSession.getId()).isEmpty());
        assertTrue(workspaces.getWorkspace(forceWs.id()).isEmpty());
        String manifest = service.readManifest(forcePreview.operationId()).orElse("");
        assertTrue(manifest.contains("\"forceDelete\""));
        assertTrue(manifest.contains("true"));
    }

    @Test
    void projectsScopeDeletesActiveWorkspaceAndSessionReferences() throws Exception {
        Path dataDir = temp.resolve("projects-scope");
        Files.createDirectories(dataDir);
        SqliteDatabaseManager db = new SqliteDatabaseManager(dataDir.resolve("evo-code.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);

        Path repoDir = temp.resolve("projects-repo");
        Files.createDirectories(repoDir.resolve(".git"));
        Files.writeString(repoDir.resolve("Main.java"), "class Main {}");
        var ws = workspaces.createWorkspace("active-project", WorkspaceMode.LOCAL,
                repoDir.toString());
        workspaces.addRepository(ws.id(), new RepositoryRef("repo-p", "repo-p",
                repoDir.toString(), null, "main", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "active project session", ws.id(), "enr", "m", AgentRole.MAIN, null));
        sessions.transition(session.getId(), SessionState.RUNNING);
        sessions.appendMessage(session.getId(), MessageRole.USER, "active project chat");
        db.inTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO events(id, session_id, type, sequence, timestamp, data_json) "
                            + "VALUES (?,?,?,?,?,?)")) {
                ps.setString(1, "ev-project");
                ps.setString(2, session.getId());
                ps.setString(3, "TEST");
                ps.setLong(4, 1);
                ps.setString(5, Instant.now().toString());
                ps.setString(6, "{}");
                ps.executeUpdate();
            }
        });

        EvoCodeCleanupService service = new EvoCodeCleanupService(dataDir);
        CleanupPreview preview = service.preview(CleanupScope.PROJECTS);
        CleanupCategorySummary projects = preview.category(CleanupCategory.PROJECTS);
        assertEquals(1, projects.found());
        assertEquals(1, projects.toDelete());
        assertEquals(0, projects.blocked());
        assertTrue(projects.items().stream().allMatch(i ->
                i.action() == eu.kalafatic.evocode.core.service.CleanupAction.DELETE));

        CleanupExecutionResult result = service.execute(preview.operationId(),
                CleanupScope.PROJECTS, true);
        assertEquals("COMPLETED", result.status(), String.valueOf(result.items().stream()
                .filter(i -> "FAILED".equals(i.result())).map(i -> i.id() + ":"
                        + i.failureReason()).toList()));
        assertTrue(workspaces.getWorkspace(ws.id()).isEmpty());
        assertTrue(sessions.getSession(session.getId()).isEmpty());
        assertEquals(0L, db.query(connection -> {
            try (var st = connection.createStatement();
                 var rs = st.executeQuery("SELECT COUNT(*) FROM events WHERE session_id = '"
                         + "ev-project'")) {
                rs.next();
                return rs.getLong(1);
            }
        }));
        assertTrue(Files.isRegularFile(repoDir.resolve("Main.java")));
        assertTrue(Files.isDirectory(repoDir.resolve(".git")));
    }

    @Test
    void interruptedPreviewCanBeRetriedSafely() throws Exception {
        Path dataDir = temp.resolve("retry-case");
        Files.createDirectories(dataDir);
        SqliteDatabaseManager db = new SqliteDatabaseManager(dataDir.resolve("evo-code.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        var ws = workspaces.createWorkspace("retry-project", WorkspaceMode.LOCAL,
                temp.resolve("retry-root").toString());
        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "retry session", ws.id(), "enr", "m", AgentRole.MAIN, null));
        sessions.transition(session.getId(), SessionState.RUNNING);
        sessions.appendMessage(session.getId(), MessageRole.USER, "retry");
        sessions.transition(session.getId(), SessionState.COMPLETED);

        EvoCodeCleanupService service = new EvoCodeCleanupService(dataDir);
        CleanupPreview preview = service.preview(CleanupScope.GLOBAL);
        String manifestBefore = service.readManifest(preview.operationId()).orElse("");
        assertTrue(manifestBefore.contains("\"status\" : \"PREVIEW\"")
                || manifestBefore.contains("\"status\":\"PREVIEW\""));

        // Simulate interruption/work performed between preview and execute.
        sessions.deleteSession(session.getId());
        CleanupExecutionResult result = service.execute(preview.operationId(),
                CleanupScope.GLOBAL, true);
        assertEquals("COMPLETED", result.status());
        assertTrue(workspaces.getWorkspace(ws.id()).isEmpty());
        assertTrue(service.readManifest(preview.operationId()).orElse("")
                .contains("COMPLETED"));
        assertNotNull(result.manifestPath());
    }
}
