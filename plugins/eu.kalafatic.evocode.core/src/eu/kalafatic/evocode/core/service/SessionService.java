package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.Message;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Session application service contract.
 *
 * <p>The single authority for session creation, state transitions and message history in
 * EVO-Code. All clients (RCP, Web, HTTP API) use this contract; no client mutates sessions
 * directly. Implementations must validate transitions through the session state machine,
 * persist before publishing events, and serialize concurrent mutations per session.</p>
 */
public interface SessionService {

    Session createSession(CreateSessionRequest request);

    Optional<Session> getSession(String sessionId);

    List<Session> listSessions(String workspaceId);

    /**
     * Performs a validated state transition.
     *
     * @throws InvalidStateTransitionException when the transition is not permitted
     */
    Session transition(String sessionId, SessionState target);

    Message appendMessage(String sessionId, MessageRole role, String content);

    /**
     * Appends one message together with its structured metadata (quotes, comments and
     * attachment references as JSON). The default implementation preserves the historical
     * plain-message contract for implementations that do not support metadata; the
     * durable implementation persists it.
     */
    default Message appendMessage(String sessionId, MessageRole role, String content,
                                  String metadataJson) {
        return appendMessage(sessionId, role, content);
    }

    List<Message> listMessages(String sessionId);

    /**
     * Renames a session. The new title must not be blank; a blank title is rejected.
     * Published as {@code SESSION_RENAMED} after persistence.
     *
     * @throws IllegalArgumentException when the session does not exist or the title is blank
     */
    Session renameSession(String sessionId, String newTitle);

    /**
     * Atomically records engineering metadata (for example the persisted engineering
     * outcome) on the existing session record. Default implementation is a no-op for
     * minimal test doubles; durable and in-memory services persist and publish it.
     */
    default Session updateMetadata(String sessionId, Map<String, String> updates) {
        return getSession(sessionId).orElseThrow(
                () -> new IllegalArgumentException("Unknown session: " + sessionId));
    }

    /**
     * Deletes a session together with its message history. Idempotent for unknown ids.
     * Published as {@code SESSION_DELETED} after persistence.
     */
    void deleteSession(String sessionId);

    /**
     * Single authoritative completion decision. Re-evaluates a WAITING_FOR_APPROVAL
     * session against persisted evidence (change sets, reviews, verifications) and
     * transitions it to COMPLETED only when satisfied. The default implementation is a
     * no-op for in-memory fallbacks; the durable implementation overrides it.
     */
    default Session evaluateCompletion(String sessionId) {
        return getSession(sessionId).orElseThrow(
                () -> new IllegalArgumentException("Unknown session: " + sessionId));
    }

    /**
     * Runs an operation while holding the per-session mutation lock. Services that make
     * multi-step session decisions (for example transitioning to RUNNING, executing a
     * mutating tool and returning to SUSPENDED) use this to keep concurrent requests on
     * one session deterministic. Implementations with no shared state default to direct
     * execution.
     */
    default <T> T withSessionLock(String sessionId,
                                  java.util.function.Supplier<T> operation) {
        return operation.get();
    }

    /** Request payload for session creation. */
    record CreateSessionRequest(
            String title,
            String workspaceId,
            String providerId,
            String modelId,
            AgentRole agentRole,
            Map<String, String> metadata
    ) {
        public CreateSessionRequest {
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }
}
