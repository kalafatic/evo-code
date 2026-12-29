package eu.kalafatic.evocode.core.service;

import java.time.Instant;
import java.util.List;

/** Result of an executed CLEAN operation, backed by a persisted manifest. */
public record CleanupExecutionResult(
        String operationId,
        String application,
        Instant executedAt,
        String status,
        String manifestPath,
        List<CleanupItemResult> items) {

    public CleanupExecutionResult {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
