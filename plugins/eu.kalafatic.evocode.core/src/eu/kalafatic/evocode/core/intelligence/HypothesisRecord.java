package eu.kalafatic.evocode.core.intelligence;

/** Concise actionable reasoning artifact; never a private chain-of-thought transcript. */
public record HypothesisRecord(
        String id,
        String sessionId,
        String statement,
        String predictions,
        String status,
        double confidence,
        String evidence,
        String parentId,
        long createdAtEpochMs,
        long updatedAtEpochMs
) {
    public static final String PROPOSED = "PROPOSED";
    public static final String UNDER_TEST = "UNDER_TEST";
    public static final String SUPPORTED = "SUPPORTED";
    public static final String REFUTED = "REFUTED";
    public static final String ABANDONED = "ABANDONED";

    public HypothesisRecord {
        id = id == null ? "" : id;
        sessionId = sessionId == null ? "" : sessionId;
        statement = statement == null ? "" : statement;
        predictions = predictions == null ? "" : predictions;
        status = status == null || status.isBlank() ? PROPOSED : status;
        confidence = Math.max(0.0, Math.min(1.0, confidence));
        evidence = evidence == null ? "" : evidence;
        parentId = parentId == null ? "" : parentId;
    }

    public HypothesisRecord withResult(String newStatus, double newConfidence,
                                       String newEvidence) {
        return new HypothesisRecord(id, sessionId, statement, predictions, newStatus,
                newConfidence, newEvidence, parentId, createdAtEpochMs,
                System.currentTimeMillis());
    }
}
