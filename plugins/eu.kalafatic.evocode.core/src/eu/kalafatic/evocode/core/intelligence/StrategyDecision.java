package eu.kalafatic.evocode.core.intelligence;

/** Durable explanation of the unified harness strategy selection/transition. */
public record StrategyDecision(
        String id,
        String sessionId,
        ExecutionStrategy strategy,
        String taskClass,
        int complexity,
        double ambiguity,
        int evolutionPressure,
        double opportunityScore,
        String reason,
        String planSummary,
        long createdAtEpochMs
) {
    public StrategyDecision {
        id = id == null ? "" : id;
        sessionId = sessionId == null ? "" : sessionId;
        strategy = strategy == null ? ExecutionStrategy.DIRECT : strategy;
        taskClass = taskClass == null || taskClass.isBlank() ? "GENERIC" : taskClass;
        complexity = Math.max(1, complexity);
        ambiguity = Math.max(0.0, Math.min(1.0, ambiguity));
        evolutionPressure = Math.max(0, Math.min(100, evolutionPressure));
        opportunityScore = Math.max(0.0, Math.min(1.0, opportunityScore));
        reason = reason == null ? "" : reason;
        planSummary = planSummary == null ? "" : planSummary;
    }
}
