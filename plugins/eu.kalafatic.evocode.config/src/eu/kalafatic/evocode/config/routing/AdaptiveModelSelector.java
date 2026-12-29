package eu.kalafatic.evocode.config.routing;

import eu.kalafatic.evocode.core.model.ModelPerformance;
import eu.kalafatic.evocode.core.service.ModelPerformanceService;

import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;

/**
 * Adaptive model selection: ranks candidate provider/model pairs by observed execution
 * history (success rate, latency) so automatic routing prefers models that have actually
 * performed well. Explicit user overrides bypass this selector entirely (handled upstream).
 */
public final class AdaptiveModelSelector {

    private final Supplier<ModelPerformanceService> performanceSupplier;

    public AdaptiveModelSelector(Supplier<ModelPerformanceService> performanceSupplier) {
        this.performanceSupplier = performanceSupplier == null ? () -> null : performanceSupplier;
    }

    /** Returns candidates ordered best-first. The input order is preserved on ties/history-absent. */
    public List<ModelSelection> rank(List<ModelSelection> candidates) {
        ModelPerformanceService performance = performanceSupplier.get();
        if (performance == null || candidates == null || candidates.size() <= 1) {
            return candidates == null ? List.of() : List.copyOf(candidates);
        }
        return candidates.stream()
                .sorted(Comparator.comparingDouble(
                        (ModelSelection c) -> -score(performance, c))
                        .thenComparingInt(candidates::indexOf))
                .toList();
    }

    /** Selects the best candidate, or {@code null} when the list is empty. */
    public ModelSelection select(List<ModelSelection> candidates) {
        List<ModelSelection> ranked = rank(candidates);
        return ranked.isEmpty() ? null : ranked.get(0);
    }

    private static double score(ModelPerformanceService performance,
                                ModelSelection candidate) {
        List<ModelPerformance> samples = performance.recent(candidate.providerId(),
                candidate.modelId(), 20);
        if (samples.isEmpty()) {
            return 0.5; // neutral prior for unobserved models
        }
        double successRate = (double) samples.stream()
                .filter(ModelPerformance::success).count() / samples.size();
        // Independent-evaluation outcomes carry more signal than raw success: a model whose
        // work PASSED verification is weighted higher than one that merely did not throw.
        double avgVerdict = samples.stream()
                .mapToDouble(s -> verdictWeight(s.evaluationVerdict())).average().orElse(0.5);
        double avgLatencyMs = samples.stream().mapToLong(ModelPerformance::durationMs)
                .average().orElse(0.0);
        double latencyPenalty = avgLatencyMs > 0
                ? Math.min(avgLatencyMs / 60000.0, 0.3) : 0.0;
        return 0.5 * successRate + 0.5 * avgVerdict - latencyPenalty;
    }

    private static double verdictWeight(String verdict) {
        if (verdict == null || verdict.isBlank()) {
            return 0.5; // no independent evaluation recorded
        }
        return switch (verdict) {
            case "PASS" -> 1.0;
            case "PASS_WITH_LIMITATIONS" -> 0.75;
            case "NEEDS_REWORK" -> 0.25;
            default -> 0.0; // FAIL, BLOCKED, INCONCLUSIVE
        };
    }
}
