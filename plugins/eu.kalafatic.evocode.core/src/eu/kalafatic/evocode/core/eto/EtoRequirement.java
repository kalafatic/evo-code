package eu.kalafatic.evocode.core.eto;

import java.time.Instant;

/** One structured, traceable engineering requirement. */
public record EtoRequirement(
        String id,
        String workflowId,
        String description,
        String classification,
        String acceptanceCriterion,
        String clarificationStatus,
        String traceability,
        Instant createdAt
) {
    public EtoRequirement {
        classification = classification == null ? EtoRequirementClass.MANDATORY.name()
                : classification;
        acceptanceCriterion = acceptanceCriterion == null ? "" : acceptanceCriterion;
        clarificationStatus = clarificationStatus == null ? "RESOLVED" : clarificationStatus;
        traceability = traceability == null ? "" : traceability;
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }

    public EtoRequirement withTraceability(String value) {
        return new EtoRequirement(id, workflowId, description, classification,
                acceptanceCriterion, clarificationStatus, value, createdAt);
    }

    public EtoRequirement withClarificationStatus(String value) {
        return new EtoRequirement(id, workflowId, description, classification,
                acceptanceCriterion, value, traceability, createdAt);
    }
}
