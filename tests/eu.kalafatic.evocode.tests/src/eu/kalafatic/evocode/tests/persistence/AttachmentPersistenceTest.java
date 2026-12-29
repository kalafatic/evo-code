package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.AttachmentService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteAttachmentService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Durable attachment authority: text extraction, ownership, limits, restart survival. */
class AttachmentPersistenceTest {

    @TempDir
    Path temp;

    private SqliteDatabaseManager database;
    private SqliteAttachmentService attachments;
    private SqliteSessionService sessions;
    private String sessionId;
    private String otherSessionId;

    @BeforeEach
    void setUp() {
        database = new SqliteDatabaseManager(temp.resolve("evo-code.db"));
        new SchemaMigrationService(database).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(database, bus);
        sessions = new SqliteSessionService(database, bus, workspaces);
        attachments = new SqliteAttachmentService(database, temp.resolve("data"));

        var workspace = workspaces.createWorkspace("attachments", WorkspaceMode.LOCAL,
                temp.resolve("ws").toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("r1", "repo",
                temp.resolve("repo").toString(), null, "master",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));
        sessionId = sessions.createSession(new SessionService.CreateSessionRequest(
                "one", workspace.id(), null, null, null, null)).getId();
        otherSessionId = sessions.createSession(new SessionService.CreateSessionRequest(
                "two", workspace.id(), null, null, null, null)).getId();
    }

    @Test
    void textAttachmentExtractsContentAndPersistsAcrossRestart() {
        byte[] content = "public class A {}\n".getBytes(StandardCharsets.UTF_8);
        ContentAttachment stored = attachments.store(sessionId, "A.java",
                "text/x-java", content);

        assertEquals("A.java", stored.filename());
        assertEquals("text/x-java", stored.mimeType());
        assertEquals(content.length, stored.sizeBytes());
        assertTrue(stored.checksum().startsWith("sha256:"));
        assertTrue(stored.available());
        assertEquals("public class A {}\n", stored.textContent());

        SqliteAttachmentService restarted = new SqliteAttachmentService(database,
                temp.resolve("data"));
        ContentAttachment loaded = restarted.find(stored.id()).orElseThrow();
        assertEquals(stored.checksum(), loaded.checksum());
        assertEquals(stored.textContent(), loaded.textContent());
        assertEquals(1, restarted.listBySession(sessionId).size());
    }

    @Test
    void ownershipIsValidatedAcrossSessions() {
        ContentAttachment stored = attachments.store(sessionId, "notes.txt",
                "text/plain", "hello".getBytes(StandardCharsets.UTF_8));
        assertTrue(attachments.findForSession(stored.id(), sessionId).isPresent());
        assertFalse(attachments.findForSession(stored.id(), otherSessionId).isPresent());
    }

    @Test
    void oversizedAndEmptyUploadsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> attachments.store(sessionId,
                "empty.txt", "text/plain", new byte[0]));
        byte[] tooLarge = new byte[AttachmentService.MAX_ATTACHMENT_BYTES + 1];
        assertThrows(IllegalArgumentException.class, () -> attachments.store(sessionId,
                "large.bin", "application/octet-stream", tooLarge));
    }

    @Test
    void binaryContentIsStoredWithoutTextExtraction() {
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 1, 2, 3};
        ContentAttachment stored = attachments.store(sessionId, "shot.png",
                "image/png", png);
        assertTrue(stored.available());
        assertEquals(null, stored.textContent());
        assertFalse(stored.hasText());
        assertEquals(ContentAttachment.BINARY_AVAILABLE, stored.status());
        assertTrue(stored.binary());
    }

    @Test
    void textAttachmentIsMarkedTextExtractedAndUnsupportedIsReported() {
        ContentAttachment text = attachments.store(sessionId, "A.java", "text/x-java",
                "class A {}".getBytes(StandardCharsets.UTF_8));
        assertEquals(ContentAttachment.TEXT_EXTRACTED, text.status());
        assertTrue(text.analyzed());
        assertFalse(text.unsupported());

        // An unrecognized binary format is stored but explicitly reported unsupported.
        ContentAttachment archive = attachments.store(sessionId, "bundle.zip",
                "application/zip", new byte[]{1, 2, 3, 4, 5});
        assertEquals(ContentAttachment.UNSUPPORTED, archive.status());
        assertTrue(archive.unsupported());
        assertTrue(archive.available());
        assertFalse(archive.analyzed());
        assertFalse(archive.hasText());
    }

    @Test
    void deleteRemovesMetadataAndContent() throws Exception {
        ContentAttachment stored = attachments.store(sessionId, "temp.log",
                "text/plain", "line".getBytes(StandardCharsets.UTF_8));
        Path content = Path.of(stored.storageRef());
        assertTrue(Files.exists(content));
        attachments.delete(stored.id());
        assertTrue(attachments.find(stored.id()).isEmpty());
        assertFalse(Files.exists(content));
    }
}
