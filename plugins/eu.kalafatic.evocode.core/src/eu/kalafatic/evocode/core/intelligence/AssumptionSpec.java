package eu.kalafatic.evocode.core.intelligence;

/** Explicit assumption recorded when proceeding without asking the user. */
public record AssumptionSpec(
        String id,
        String statement,
        String rationale,
        String source,
        double confidence,
        String status
) {
    public AssumptionSpec {
        id = id == null ? "" : id;
        statement = statement == null ? "" : statement;
        rationale = rationale == null ? "" : rationale;
        source = source == null ? "MODEL_OR_CONVENTION" : source;
        confidence = Math.max(0.0, Math.min(1.0, confidence));
        status = status == null || status.isBlank() ? "PROPOSED" : status;
    }
}
