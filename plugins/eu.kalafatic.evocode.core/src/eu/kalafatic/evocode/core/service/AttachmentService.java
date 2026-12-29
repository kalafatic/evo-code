package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.ContentAttachment;

import java.util.List;
import java.util.Optional;

/**
 * Durable attachment authority.
 *
 * <p>Attachments are stored outside the conversation as content-addressed artifacts and
 * referenced by stable ids. Neither the model prompt nor the message table contains large
 * binary payloads. Implementations validate size and ownership, never expose local
 * filesystem paths to clients, and survive process restarts.</p>
 */
public interface AttachmentService {

    /** Maximum accepted upload size (bytes). */
    int MAX_ATTACHMENT_BYTES = 10 * 1024 * 1024;

    /**
     * Stores one uploaded file and returns its durable metadata. Text-like files have
     * their textual representation extracted (bounded) for prompt construction.
     *
     * @param sessionId owning session, or {@code null} when uploaded before a session
     *                  exists
     * @throws IllegalArgumentException when the file is empty, too large or has an
     *                                  invalid name
     */
    ContentAttachment store(String sessionId, String filename, String mimeType,
                            byte[] content);

    /** Finds an attachment by stable id. */
    Optional<ContentAttachment> find(String id);

    /** Finds an attachment and validates session ownership when both ids are known. */
    default Optional<ContentAttachment> findForSession(String id, String sessionId) {
        return find(id).filter(attachment ->
                attachment.sessionId() == null || sessionId == null
                        || attachment.sessionId().equals(sessionId));
    }

    /** Lists attachments of one session, oldest first. */
    List<ContentAttachment> listBySession(String sessionId);

    /** Removes an attachment and its stored content. Idempotent. */
    void delete(String id);
}
