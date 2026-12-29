package eu.kalafatic.evocode.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * One user intervention in an executing engineering task. Interventions are native to
 * EVO-Code: they are bound to the session and, where applicable, to a specific candidate,
 * ChangeSet and source/diff revision, and they carry a lifecycle
 * (RECEIVED → ANALYZED → a decision) distinct from the session's own execution lifecycle.
 */
public record Intervention(
        String id,
        String sessionId,
        String kind,
        String content,
        String sourceReference,
        String targetCandidateId,
        String targetChangeSetId,
        String status,
        String decision,
        String response,
        Instant createdAt,
        Instant decidedAt
) {
    public Intervention {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sessionId, "sessionId");
        kind = kind == null || kind.isBlank() ? COMMENT : kind;
        content = content == null ? "" : content;
        status = status == null || status.isBlank() ? RECEIVED : status;
    }

    /** Intervention kinds. */
    public static final String COMMENT = "COMMENT";
    public static final String SUGGESTION = "SUGGESTION";
    public static final String CHANGE_REQUEST = "CHANGE_REQUEST";
    public static final String CORRECTION = "CORRECTION";
    public static final String REJECTION = "REJECTION";
    public static final String ALTERNATIVE_REQUEST = "ALTERNATIVE_REQUEST";
    public static final String QUESTION = "QUESTION";
    public static final String APPROVAL = "APPROVAL";
    public static final String PRIORITY_CHANGE = "PRIORITY_CHANGE";
    public static final String DIRECTION_CHANGE = "DIRECTION_CHANGE";

    /** Intervention lifecycle states. */
    public static final String RECEIVED = "RECEIVED";
    public static final String ANALYZED = "ANALYZED";
    public static final String ACCEPTED = "ACCEPTED";
    public static final String REJECTED = "REJECTED";
    public static final String DEFERRED = "DEFERRED";
    public static final String CLARIFICATION_REQUESTED = "CLARIFICATION_REQUESTED";
    public static final String APPLIED = "APPLIED";

    /**
     * True when this kind is an instruction that authorizes source modification (as opposed
     * to discussion such as COMMENT/QUESTION/SUGGESTION).
     */
    public boolean authorizesModification() {
        return switch (kind) {
            case CHANGE_REQUEST, CORRECTION, REJECTION, ALTERNATIVE_REQUEST,
                    DIRECTION_CHANGE, PRIORITY_CHANGE -> true;
            default -> false;
        };
    }
}
