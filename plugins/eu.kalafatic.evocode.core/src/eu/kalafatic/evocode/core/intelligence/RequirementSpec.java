package eu.kalafatic.evocode.core.intelligence;

/** Structured requirement extracted from user intent or verified discovery. */
public record RequirementSpec(
        String id,
        String description,
        String classification,
        String acceptanceCriterion,
        String source,
        double confidence,
        String status
) {
    public static final String MANDATORY = "MANDATORY";
    public static final String OPTIONAL = "OPTIONAL";
    public static final String CONDITIONAL = "CONDITIONAL";
    public static final String INFORMATIONAL = "INFORMATIONAL";
    public static final String EXCLUDED = "EXCLUDED";

    public RequirementSpec {
        id = id == null ? "" : id;
        description = description == null ? "" : description;
        classification = classification == null ? MANDATORY : classification;
        acceptanceCriterion = acceptanceCriterion == null ? "" : acceptanceCriterion;
        source = source == null ? "USER" : source;
        confidence = Math.max(0.0, Math.min(1.0, confidence));
        status = status == null || status.isBlank() ? "OPEN" : status;
    }
}
