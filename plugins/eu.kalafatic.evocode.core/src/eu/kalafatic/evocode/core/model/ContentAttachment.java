package eu.kalafatic.evocode.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * One file attached to a structured user turn.
 *
 * <p>The record carries both the durable storage reference and (for text-like files) the
 * extracted textual representation. Large binary content is never placed in a model
 * prompt: it stays behind {@link #storageRef()} and is resolved through the attachment
 * service. {@link #status()} describes the upload/processing lifecycle.</p>
 */
public record ContentAttachment(
        String id,
        String sessionId,
        String filename,
        String mimeType,
        long sizeBytes,
        String checksum,
        String storageRef,
        String status,
        String textContent,
        String error,
        Instant createdAt
) {

    public static final String UPLOADED = "UPLOADED";
    public static final String AVAILABLE = "AVAILABLE";
    public static final String TEXT_EXTRACTED = "TEXT_EXTRACTED";
    public static final String BINARY_AVAILABLE = "BINARY_AVAILABLE";
    public static final String PROCESSING = "PROCESSING";
    public static final String UNSUPPORTED = "UNSUPPORTED";
    public static final String FAILED = "FAILED";

    public ContentAttachment {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(filename, "filename");
        mimeType = mimeType == null || mimeType.isBlank()
                ? "application/octet-stream" : mimeType;
        sizeBytes = Math.max(0, sizeBytes);
        checksum = checksum == null ? "" : checksum;
        storageRef = storageRef == null ? "" : storageRef;
        status = status == null || status.isBlank() ? AVAILABLE : status;
        error = error == null ? "" : error;
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }

    /** True when the attachment can be resolved and referenced (stored, not failed). */
    public boolean available() {
        return !FAILED.equals(status) && !PROCESSING.equals(status);
    }

    /** True when extracted text is available for prompt construction. */
    public boolean hasText() {
        return textContent != null && !textContent.isBlank();
    }

    /** True when the content was actually analyzed (text extracted). */
    public boolean analyzed() {
        return hasText();
    }

    /** True when the attachment is stored but has no analyzable text payload. */
    public boolean binary() {
        return available() && !hasText();
    }

    /** True when the stored format is recognized but not analyzable as text. */
    public boolean unsupported() {
        return UNSUPPORTED.equals(status);
    }

    /** Reference form: same attachment without the extracted textual payload. */
    public ContentAttachment reference() {
        return new ContentAttachment(id, sessionId, filename, mimeType, sizeBytes,
                checksum, storageRef, status, null, error, createdAt);
    }
}
