package eu.kalafatic.evocode.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * One observed performance sample of a specific model/provider: duration, success or
 * failure, the independent evaluation verdict, tool-call reliability and the error (if any).
 * Accumulated samples drive adaptive model selection and provider substitution, so routing
 * reflects actual execution history rather than static configuration alone.
 */
public record ModelPerformance(
        String id,
        String providerId,
        String modelId,
        String sessionId,
        String agentRunId,
        String role,
        boolean success,
        String evaluationVerdict,
        long durationMs,
        int toolCalls,
        String error,
        Instant recordedAt
) {
    public ModelPerformance {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(providerId, "providerId");
        Objects.requireNonNull(modelId, "modelId");
        error = error == null ? "" : error;
    }
}
