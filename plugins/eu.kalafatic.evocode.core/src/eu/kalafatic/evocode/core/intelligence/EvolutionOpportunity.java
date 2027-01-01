package eu.kalafatic.evocode.core.intelligence;

import java.util.List;

/** Evidence-based opportunity assessment for optional evolutionary exploration. */
public record EvolutionOpportunity(
        String id,
        String sessionId,
        double score,
        double uncertainty,
        int alternativeCount,
        double expectedImprovement,
        double experimentCost,
        double measurability,
        double wrongChoiceRisk,
        double resourcesAvailable,
        double historicalEvidence,
        List<String> reasons,
        long createdAtEpochMs
) {
    public EvolutionOpportunity {
        id = id == null ? "" : id;
        sessionId = sessionId == null ? "" : sessionId;
        score = clamp(score);
        uncertainty = clamp(uncertainty);
        alternativeCount = Math.max(0, alternativeCount);
        expectedImprovement = clamp(expectedImprovement);
        experimentCost = clamp(experimentCost);
        measurability = clamp(measurability);
        wrongChoiceRisk = clamp(wrongChoiceRisk);
        resourcesAvailable = clamp(resourcesAvailable);
        historicalEvidence = clamp(historicalEvidence);
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }

    private static double clamp(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }
}
