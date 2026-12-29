package eu.kalafatic.evocode.persistence.service;

import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.core.service.AttachmentService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * SQLite-backed attachment authority (WP structured input).
 *
 * <p>Content is stored as a content-addressed artifact below the EVO-Code data directory;
 * only metadata (including a bounded textual extraction) is kept in the database. Local
 * filesystem paths never leave the service.</p>
 */
public final class SqliteAttachmentService implements AttachmentService {

    /** Bounded text extraction: enough for an engineering file without exhausting the prompt. */
    private static final int MAX_TEXT_BYTES = 200 * 1024;

    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "java", "kt", "kts", "groovy", "scala", "c", "h", "cpp", "hpp", "cc",
            "cs", "py", "rb", "go", "rs", "js", "mjs", "cjs", "ts", "tsx", "jsx",
            "json", "yaml", "yml", "toml", "xml", "xsd", "xsl", "properties", "conf",
            "ini", "cfg", "md", "markdown", "txt", "text", "log", "csv", "tsv",
            "sql", "sh", "bash", "zsh", "bat", "ps1", "gradle", "pom", "html", "htm",
            "css", "scss", "less", "svg", "diff", "patch", "stacktrace", "out", "err");

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg");

    private static final Set<String> DOCUMENT_EXTENSIONS = Set.of("pdf");

    private final SqliteDatabaseManager database;
    private final Path attachmentsDir;

    public SqliteAttachmentService(SqliteDatabaseManager database, Path dataDir) {
        this.database = Objects.requireNonNull(database, "database");
        Path root = Objects.requireNonNull(dataDir, "dataDir").resolve("attachments");
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create attachment directory "
                    + root, e);
        }
        this.attachmentsDir = root;
    }

    @Override
    public ContentAttachment store(String sessionId, String filename, String mimeType,
                                   byte[] content) {
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("Attachment is empty");
        }
        if (content.length > MAX_ATTACHMENT_BYTES) {
            throw new IllegalArgumentException("Attachment exceeds the "
                    + (MAX_ATTACHMENT_BYTES / (1024 * 1024)) + " MiB limit");
        }
        String safeName = sanitizeFilename(filename);
        String resolvedMime = resolveMimeType(safeName, mimeType);
        String checksum = sha256(content);
        String id = UUID.randomUUID().toString();
        Path target = attachmentsDir.resolve(id);
        Path temporary = attachmentsDir.resolve(id + ".tmp");
        try {
            Files.write(temporary, content);
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            deleteQuietly(temporary);
            throw new IllegalStateException("Cannot store attachment content", e);
        }
        String extracted = extractText(safeName, resolvedMime, content);
        String status = extracted != null
                ? ContentAttachment.TEXT_EXTRACTED
                : classifyBinary(safeName, resolvedMime);
        ContentAttachment attachment = new ContentAttachment(id, sessionId, safeName,
                resolvedMime, content.length, checksum, target.toString(),
                status, extracted, "", Instant.now());
        try {
            database.inTransaction(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO attachments(id, session_id, filename, mime_type,"
                                + " size_bytes, checksum, storage_path, text_content,"
                                + " status, error, created_at)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
                    statement.setString(1, attachment.id());
                    statement.setString(2, attachment.sessionId());
                    statement.setString(3, attachment.filename());
                    statement.setString(4, attachment.mimeType());
                    statement.setLong(5, attachment.sizeBytes());
                    statement.setString(6, attachment.checksum());
                    statement.setString(7, attachment.storageRef());
                    statement.setString(8, attachment.textContent());
                    statement.setString(9, attachment.status());
                    statement.setString(10, attachment.error());
                    statement.setString(11, attachment.createdAt().toString());
                    statement.executeUpdate();
                }
            });
            return attachment;
        } catch (RuntimeException e) {
            deleteQuietly(target);
            throw e;
        }
    }

    @Override
    public Optional<ContentAttachment> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return database.query(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM attachments WHERE id = ?")) {
                statement.setString(1, id);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.<ContentAttachment>empty();
                }
            }
        });
    }

    @Override
    public List<ContentAttachment> listBySession(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        return database.query(connection -> {
            List<ContentAttachment> result = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM attachments WHERE session_id = ?"
                            + " ORDER BY created_at ASC")) {
                statement.setString(1, sessionId);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        result.add(map(rs));
                    }
                }
            }
            return result;
        });
    }

    @Override
    public void delete(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        Optional<ContentAttachment> existing = find(id);
        database.inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM attachments WHERE id = ?")) {
                statement.setString(1, id);
                statement.executeUpdate();
            }
        });
        existing.ifPresent(attachment ->
                deleteQuietly(Path.of(attachment.storageRef())));
    }

    private static ContentAttachment map(ResultSet rs) throws java.sql.SQLException {
        String text = rs.getString("text_content");
        return new ContentAttachment(rs.getString("id"), rs.getString("session_id"),
                rs.getString("filename"), rs.getString("mime_type"),
                rs.getLong("size_bytes"), rs.getString("checksum"),
                rs.getString("storage_path"), rs.getString("status"), text,
                rs.getString("error"), Instant.parse(rs.getString("created_at")));
    }

    private static String sanitizeFilename(String filename) {
        String value = filename == null ? "" : filename.trim();
        value = value.replace('\\', '/');
        int slash = value.lastIndexOf('/');
        if (slash >= 0) {
            value = value.substring(slash + 1);
        }
        value = value.replaceAll("[\\p{Cntrl}]", "").trim();
        if (value.isEmpty() || value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException("Attachment filename is invalid");
        }
        if (value.length() > 200) {
            value = value.substring(value.length() - 200);
        }
        return value;
    }

    private static String resolveMimeType(String filename, String mimeType) {
        if (mimeType != null && !mimeType.isBlank()
                && !mimeType.equalsIgnoreCase("application/octet-stream")) {
            return mimeType;
        }
        String extension = extension(filename);
        return switch (extension) {
            case "json" -> "application/json";
            case "xml", "xsd", "xsl", "pom" -> "application/xml";
            case "yaml", "yml" -> "application/yaml";
            case "md", "markdown" -> "text/markdown";
            case "html", "htm" -> "text/html";
            case "css" -> "text/css";
            case "js", "mjs", "cjs" -> "text/javascript";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "svg" -> "image/svg+xml";
            case "pdf" -> "application/pdf";
            default -> looksTextual(extension) ? "text/plain"
                    : "application/octet-stream";
        };
    }

    /** Extracts a bounded textual representation for text-like files. */
    private static String extractText(String filename, String mimeType, byte[] content) {
        String extension = extension(filename);
        boolean textual = mimeType.startsWith("text/")
                || mimeType.contains("json") || mimeType.contains("xml")
                || mimeType.contains("yaml") || mimeType.contains("javascript")
                || mimeType.contains("x-sh") || mimeType.contains("sql")
                || looksTextual(extension);
        if (!textual) {
            return null;
        }
        int length = Math.min(content.length, MAX_TEXT_BYTES);
        if (containsNul(content, length)) {
            return null;
        }
        return new String(content, 0, length, StandardCharsets.UTF_8);
    }

    private static boolean looksTextual(String extension) {
        return TEXT_EXTENSIONS.contains(extension);
    }

    /** Classifies a non-text attachment: recognized binary/document vs unsupported format. */
    private static String classifyBinary(String filename, String mimeType) {
        if (mimeType != null && (mimeType.startsWith("image/")
                || mimeType.equals("application/pdf"))) {
            return ContentAttachment.BINARY_AVAILABLE;
        }
        String extension = extension(filename);
        if (IMAGE_EXTENSIONS.contains(extension) || DOCUMENT_EXTENSIONS.contains(extension)) {
            return ContentAttachment.BINARY_AVAILABLE;
        }
        return ContentAttachment.UNSUPPORTED;
    }

    private static String extension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot < 0 || dot == filename.length() - 1
                ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static boolean containsNul(byte[] content, int length) {
        for (int i = 0; i < length; i++) {
            if (content[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static String sha256(byte[] content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >> 4) & 0xF, 16))
                        .append(Character.forDigit(value & 0xF, 16));
            }
            return "sha256:" + hex;
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // orphaned content is harmless; metadata is authoritative
        }
    }
}
