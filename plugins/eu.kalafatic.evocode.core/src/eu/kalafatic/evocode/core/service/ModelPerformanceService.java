package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.ModelPerformance;

import java.util.List;

/**
 * Durable model-performance history: the accumulated execution observations that make model
 * and provider selection adaptive. Consumers aggregate these samples (success rate, recency,
 * duration) to prefer reliable models and to substitute a provider when one becomes
 * unavailable or unreliable.
 */
public interface ModelPerformanceService {

    /** Records one performance sample. */
    ModelPerformance record(ModelPerformance sample);

    /** Recent samples for one model/provider, newest first. */
    List<ModelPerformance> recent(String providerId, String modelId, int limit);

    /** All samples recorded for a session, newest first. */
    List<ModelPerformance> bySession(String sessionId);
}
