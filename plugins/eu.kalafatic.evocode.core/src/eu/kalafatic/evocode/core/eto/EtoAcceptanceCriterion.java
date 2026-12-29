package eu.kalafatic.evocode.core.eto;

import java.time.Instant;

/** Concrete acceptance criterion with persisted verification evidence. */
public record EtoAcceptanceCriterion(
        String id,
        String workflowId,
        String requirementId,
        String criterion,
        boolean mandatory,
        String status,
        String evidence,
        Instant verifiedAt
) {
    public static final String PENDING = "PENDING";
    public static final String PASSED = "PASSED";
    public static final String FAILED = "FAILED";
    public static final String NOT_VERIFIED = "NOT_VERIFIED";

    public EtoAcceptanceCriterion {
        requirementId = requirementId == null ? "" : requirementId;
        criterion = criterion == null ? "" : criterion;
        status = status == null ? PENDING : status;
        evidence = evidence == null ? "" : evidence;
    }

    public EtoAcceptanceCriterion withResult(String newStatus, String newEvidence) {
        return new EtoAcceptanceCriterion(id, workflowId, requirementId, criterion, mandatory,
                newStatus, newEvidence, Instant.now());
    }
}
