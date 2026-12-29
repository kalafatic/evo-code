package eu.kalafatic.evocode.core.service;

/** Lightweight listing entry for a persisted cleanup manifest. */
public record CleanupManifestSummary(
        String operationId,
        String application,
        String timestamp,
        String status,
        String manifestPath,
        int toDelete,
        int failed) {
}
