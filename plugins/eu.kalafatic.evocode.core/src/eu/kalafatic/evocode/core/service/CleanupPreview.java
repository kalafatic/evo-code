package eu.kalafatic.evocode.core.service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Complete read-only preview of a CLEAN operation. */
public record CleanupPreview(
        String application,
        String operationId,
        Instant generatedAt,
        CleanupScope scope,
        int settingsRetention,
        String planHash,
        List<CleanupCategorySummary> categories) {

    public CleanupPreview {
        categories = categories == null ? List.of() : List.copyOf(categories);
    }

    public CleanupCategorySummary category(CleanupCategory category) {
        return categories.stream().filter(c -> c.category() == category).findFirst()
                .orElse(CleanupCategorySummary.empty(category));
    }

    public Optional<CleanupCategorySummary> find(CleanupCategory category) {
        return categories.stream().filter(c -> c.category() == category).findFirst();
    }
}
