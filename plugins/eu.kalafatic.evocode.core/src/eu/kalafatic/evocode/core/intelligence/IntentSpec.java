package eu.kalafatic.evocode.core.intelligence;

import java.util.List;

/** Canonical structured intent for a task/session (persisted by AdaptiveIntelligenceService). */
public record IntentSpec(
        String id,
        String sessionId,
        String task,
        String objective,
        String expectedOutcome,
        String taskClass,
        int complexity,
        double ambiguity,
        double confidence,
        String status,
        List<RequirementSpec> requirements,
        List<AssumptionSpec> assumptions,
        List<OpenQuestionSpec> openQuestions,
        String provenance,
        long createdAtEpochMs,
        long updatedAtEpochMs
) {
    public IntentSpec {
        id = id == null ? "" : id;
        sessionId = sessionId == null ? "" : sessionId;
        task = task == null ? "" : task;
        objective = objective == null ? "" : objective;
        expectedOutcome = expectedOutcome == null ? "" : expectedOutcome;
        taskClass = taskClass == null || taskClass.isBlank() ? "GENERIC" : taskClass;
        complexity = Math.max(1, complexity);
        ambiguity = Math.max(0.0, Math.min(1.0, ambiguity));
        confidence = Math.max(0.0, Math.min(1.0, confidence));
        status = status == null || status.isBlank() ? "ANALYZED" : status;
        requirements = requirements == null ? List.of() : List.copyOf(requirements);
        assumptions = assumptions == null ? List.of() : List.copyOf(assumptions);
        openQuestions = openQuestions == null ? List.of() : List.copyOf(openQuestions);
        provenance = provenance == null ? "DETERMINISTIC_ANALYSIS" : provenance;
    }
}
