package eu.kalafatic.evocode.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * One durable item of engineering experience: a validated success pattern, a failed
 * approach, task/project knowledge, or an agent-capability observation. Experience is the
 * persistent memory that later engineering tasks retrieve before choosing a strategy. Each
 * item carries an explicit verification flag so confirmed facts are never conflated with
 * unverified model-generated content.
 */
public record Experience(
        String id,
        String kind,
        String key,
        String content,
        String evidence,
        boolean success,
        boolean verified,
        String sessionId,
        Instant createdAt,
        double confidence,
        String provenance,
        String scope,
        String workspaceId,
        String taskClass,
        String conditions,
        String status,
        String supersedesId,
        String evidenceHash,
        int retrievalCount,
        Instant lastUsedAt
) {
    public Experience {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        key = key == null ? "" : key;
        content = content == null ? "" : content;
        evidence = evidence == null ? "" : evidence;
        if (confidence < 0.0 || confidence > 1.0 || Double.isNaN(confidence)) {
            confidence = 0.5;
        }
        provenance = provenance == null || provenance.isBlank() ? OBSERVED : provenance;
        scope = scope == null || scope.isBlank() ? SCOPE_GLOBAL : scope;
        workspaceId = workspaceId == null ? "" : workspaceId;
        taskClass = taskClass == null ? "" : taskClass;
        conditions = conditions == null ? "" : conditions;
        status = status == null || status.isBlank() ? STATUS_ACTIVE : status;
        supersedesId = supersedesId == null ? "" : supersedesId;
        evidenceHash = evidenceHash == null ? "" : evidenceHash;
        retrievalCount = Math.max(0, retrievalCount);
    }

    /** Backward-compatible constructor with neutral confidence and OBSERVED provenance. */
    public Experience(String id, String kind, String key, String content, String evidence,
                      boolean success, boolean verified, String sessionId, Instant createdAt) {
        this(id, kind, key, content, evidence, success, verified, sessionId, createdAt,
                0.5, OBSERVED, SCOPE_GLOBAL, "", "", "", STATUS_ACTIVE, "", "", 0, null);
    }

    /** Backward-compatible constructor without extended scope/validity metadata. */
    public Experience(String id, String kind, String key, String content, String evidence,
                      boolean success, boolean verified, String sessionId, Instant createdAt,
                      double confidence, String provenance) {
        this(id, kind, key, content, evidence, success, verified, sessionId, createdAt,
                confidence, provenance, SCOPE_GLOBAL, "", "", "", STATUS_ACTIVE, "", "", 0,
                null);
    }

    /** Returns a copy with scoped/conditional provenance metadata and validity flags. */
    public Experience withScope(String newScope, String newWorkspaceId, String newTaskClass,
                                String newConditions, String newEvidenceHash,
                                String newStatus) {
        return new Experience(id, kind, key, content, evidence, success, verified, sessionId,
                createdAt, confidence, provenance, newScope, newWorkspaceId, newTaskClass,
                newConditions, newStatus, supersedesId, newEvidenceHash, retrievalCount,
                lastUsedAt);
    }

    public Experience withStatus(String newStatus, String newSupersedesId) {
        return new Experience(id, kind, key, content, evidence, success, verified, sessionId,
                createdAt, confidence, provenance, scope, workspaceId, taskClass, conditions,
                newStatus, newSupersedesId, evidenceHash, retrievalCount, lastUsedAt);
    }

    public Experience withRetrieval(Instant usedAt) {
        return new Experience(id, kind, key, content, evidence, success, verified, sessionId,
                createdAt, confidence, provenance, scope, workspaceId, taskClass, conditions,
                status, supersedesId, evidenceHash, retrievalCount + 1, usedAt);
    }

    /** Provenance of an experience item: {@link #EVALUATION} — independently verified by the evaluator; {@link #ACCEPTANCE} — accepted by a human decision; {@link #OBSERVED} — observed but not yet independently verified or accepted. */
    public static final String EVALUATION = "EVALUATION";
    public static final String ACCEPTANCE = "ACCEPTANCE";
    public static final String OBSERVED = "OBSERVED";

    /** Experience kinds. */
    public static final String TASK = "TASK";
    public static final String PROJECT = "PROJECT";
    public static final String STRATEGY = "STRATEGY";
    public static final String AGENT_CAPABILITY = "AGENT_CAPABILITY";
    public static final String SUCCESS_PATTERN = "SUCCESS_PATTERN";
    public static final String FAILED_APPROACH = "FAILED_APPROACH";

    /** Scope and validity constants. */
    public static final String SCOPE_GLOBAL = "GLOBAL";
    public static final String SCOPE_WORKSPACE = "WORKSPACE";
    public static final String SCOPE_PROJECT = "PROJECT";
    public static final String SCOPE_TASK = "TASK";
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_STALE = "STALE";
    public static final String STATUS_INVALIDATED = "INVALIDATED";
    public static final String STATUS_SUPERSEDED = "SUPERSEDED";
}
